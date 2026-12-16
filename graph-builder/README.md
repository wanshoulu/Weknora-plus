# graph-builder-java

Node 版 `graph-builder` 后端的 **JDK 17 / Spring Boot 3** 移植，用于并入既有 Java 平台。
Node 仓待废弃，`data/` 与 `web/` 已迁入本仓 ⇒ 本仓自洽，运行期不再依赖 `../graph-builder`。

> **对拍语料已冻结**：golden 生成器 `parity/`（31 个脚本 / 23590 行）已随 Node 仓废弃一并删除。
> 29 份 golden 仍在两个模块的 `src/test/resources/parity/` 下随仓提交，`mvn -B test` 直接读、
> **不需要 Node 环境**，1783 个用例照跑（Linux/macOS 全绿；Windows 上另有 32 例因路径分隔符失败，见下）；代价是不能再重刷 golden。
> 下文批次台账里的 `parity/dump-*.js` / `emit-*.py` 命令是**历史记录**，已不可执行。
> 唯一还需要 Node 版 `data/` 的是 `NodeParityTest`（6 例，找不到目录整组跳过，不算失败）。

三条硬约束（详见 `docs/00-migration-plan.md` §2.1）：

1. **契约不变** —— URL、请求/响应字段与**字段顺序**、错误码、HTTP 状态码与 Node 版一致，前端零改动；
2. **数据不变** —— 沿用 Node 版的 `data/` 目录结构与格式（两空格缩进、键序保留、UTF-8 不转义中文），
   默认就是仓内 `./data`（`DATA_DIR` 覆盖），任何时刻切回 Node 版都不需要数据迁移；
3. **缺口不伪装** —— 未移植端点一律 `501 ORG_GRAPH_NOT_PORTED`，绝不返回「结构正确但内容为空」的假成功。

## 快速开始

```bash
# 后端构建（JDK 17 + Maven）：默认打 fat jar
mvn -q -DskipTests package
# 纯离线环境的出口：只出普通 jar（repackage 那个 goal 自己要拉七个构件，缺件时整个 package 阶段都失败）
#   ⚠ 那七个构件现已全在本地 `~/.m2` ⇒ 上一行那条 `mvn -B -o -DskipTests package` **离线也能出 fat jar**；
#     `-DskipBootJar` 退回成「宿主以 starter 方式集成、只要普通 jar」时的更快出口，不再是缺件兜底
mvn -q -DskipTests -DskipBootJar package

# 前端构建（Node ≥ 18；web/ 已迁入本仓，node_modules 随仓带来，离线可构建）
npm run install:web     # 首次或依赖变更后：cd web && npm install
npm run build:web       # cd web && npm run build（tsc && vite build）→ web/dist

# 运行：一个进程同时出 API 与页面
#   data-dir 默认仓内 ./data，web.dist-dir 默认仓内 ./web/dist，两者都按**进程工作目录**解析
#   ⇒ 请在仓库根起服务；在别处起必须给绝对路径
PORT=3000 java -jar graph-builder-server/target/graph-builder-server-1.0.0.jar
#   → http://localhost:3000/         前端（web/dist 里有 index.html 才托管，否则整体退避）
#   → http://localhost:3000/docs/    文档（docs-dir 默认仓内 ./docs，置空即关闭）
#   → http://localhost:3000/tools/   独立工具页（tools-dir 默认仓内 ./web/public/tools，置空即关闭）
#   → http://localhost:3000/healthz  探活
# 换数据目录 / 换前端产物目录 / 只要 API 不要页面：
DATA_DIR=/abs/data WEB_DIST_DIR=/abs/web/dist PORT=3000 \
  java -jar graph-builder-server/target/graph-builder-server-1.0.0.jar
WEB_DIST_DIR= java -jar graph-builder-server/target/graph-builder-server-1.0.0.jar  # 纯 API

# 外置配置：每套部署环境一份 config/config.yml（相对**进程工作目录**解析 ⇒ 请在仓库根起服务）
cp config/config.yml.example config/config.yml   # 已在 .gitignore 里，不会误提交
#   样例里全部条目默认注释掉 = 完全走 jar 内默认值；要改哪项就取消注释填值
#   优先级（已实测）：命令行 --key=value ＞ 真环境变量 ＞ config/config.yml ＞ jar 内默认值
#   ⚠ Spring Boot **不读 .env**。要复用 Node 那份 .env，得由外部把它灌进环境：
#     docker run --env-file .env … / systemd EnvironmentFile= / `set -a; source .env; set +a`

# 模板库：启动时自动把 jar 内置的 template.intent.v4.json 补进数据目录（幂等、**绝不覆盖**已有文件）
#   ⇒ 全新空 DATA_DIR 起来就能注册资产，不必先手工铺模板
# 想让「注册资产时不指定模板来源」也兜底到它（**刻意偏离 Node 的 400 契约**，默认关闭）：
DEFAULT_TEMPLATE_KEY=template.intent.v4 PORT=3000 \
  java -jar graph-builder-server/target/graph-builder-server-1.0.0.jar

# 业务日志（AppLog，**不是** slf4j 那套）：级别 debug|info|warn|error|silent，默认 info
#   行格式 <ISO> <LEVEL 左对齐5> [<module>] <message> <meta JSON>；凭据字段自动脱敏、超长自动截断
#   排障时设 debug（请求明细 / 逐批处理进度）；每个请求都会回一个 X-Request-Id 响应头，
#   前端 web/src/utils/logger.ts 打的是同一个 id ⇒ 浏览器控制台与后端日志能串成一条链
LOG_LEVEL=debug SLOW_REQUEST_MS=3000 PORT=3000 \
  java -jar graph-builder-server/target/graph-builder-server-1.0.0.jar
#   SLOW_REQUEST_MS：单个请求超过该毫秒数额外记一条「慢请求」warn（默认 5000）
#   ⚠ logging.level.* 管的是框架日志，管不到 AppLog 的业务行（详见 docs/04-integration-guide.md §5.6）

# 内存（**小内存机器务必看**）：向量缓存常驻堆 ≈ 条数 × 29KB（1024 维装箱后），默认上限
#   20000 条 ≈ 580MB，而 JVM 默认最大堆只有物理内存的 1/4 ⇒ 4GB 机器上部署大图会在
#   向量化收尾落盘时 OutOfMemoryError。条数与堆一起给最稳：
EMBEDDING_CACHE_MAX_ENTRIES=3000 PORT=3000 \
  java -Xmx2g -jar graph-builder-server/target/graph-builder-server-1.0.0.jar
#   经验公式「条数 × 29KB × 1.4 < -Xmx」；scripts/dev-up.sh 走 JAVA_OPTS="-Xmx2g" 透传。
#   详见 docs/04-integration-guide.md §7 与 docs/03-parity-testing.md §7.26 #229

# 部署闭合校验（上游 commit 7b1d6c1 起是**内容级**：标题 / Scene 字段 / SceneText 文本 /
#   HAS_SCENE·HAS_TEXT·关系边的端点身份都进校验，不再只看数量）
#   ⚠ 默认值从 warn 切成了 **fail** ⇒ 存量库若已有内容漂移，部署会**开始失败**（这是预期的，
#     报错文案会指名哪一类偏差）。应急降噪配 warn：偏差进 closure.warnings、不阻断
CLOSURE_CONTENT_STRICT=warn CLOSURE_STRICT_LEAF=warn PORT=3000 \
  java -Xmx2g -jar graph-builder-server/target/graph-builder-server-1.0.0.jar
#   两个键都**不配**时回落 Node 的默认 fail / fail。CLOSURE_STRICT_LEAF 只管 FunctionLeaf 计数
#   （warn = 少写仍恒失败、多写只告警）
#   ⚠ HUGEGRAPH_CLEAN_BATCH **别调大**（代码默认已是 100）：服务端 evaluationTimeout=30s 是硬上限，
#     实测 33k 顶点库 100≈0.3s / 300≈29.5s / 500 直接超时并整批回滚（清理看起来「没生效」）
#   详见 docs/04-integration-guide.md §7 与 docs/03-parity-testing.md §7.27

# 增量闭合加固（上游 commit f07499e 起）：闭合校验从「比数量」扩成**五类**，各自独立灰度
#   逐 ID 内容哈希 / ID 集合相等 / Milvus 标量 / 向量新鲜度 / 多余属性
#   三态：warn（默认，只告警不阻断）· fail（计入闭合失败）· off（不采集也不校验）
CLOSURE_HASH_MODE=warn CLOSURE_ID_SET_MODE=warn CLOSURE_VECTOR_SCALARS=warn \
CLOSURE_VECTOR_FRESHNESS=warn CLOSURE_PROPS_MODE=warn PORT=3000 \
  java -Xmx2g -jar graph-builder-server/target/graph-builder-server-1.0.0.jar
#   五个键都**不配**时回落代码默认 warn。⚠ 首版一律 warn 观察一版，重点看两库的系统属性 /
#     迁移残留是否造成误报，稳定后再逐个切 fail；**别配 off**（连采集都不做，等于关掉这一类）
#   告警前缀分别是 [哈希] / [ID集合] / [向量库] / [向量新鲜度] / [多余属性]

# 部署清单（记录「上一轮成功部署」无法从库内容反推的两类事实：模型指纹 + 应有数量）
#   L2 = 目标库内的 DeployMeta 顶点（权威，随库备份迁移）；L1 = 本地 JSON（快速读取 / 离线兜底）
ORG_GRAPH_MANIFEST_PATH=/abs/data/deploy-manifests.json PORT=3000 \
  java -Xmx2g -jar graph-builder-server/target/graph-builder-server-1.0.0.jar
#   留空回落 <工作目录>/data/deploy-manifests.json（⚠ Java 以**进程工作目录**为基准，Node 是仓库根）
#   ⚠ data/ 必须可写；任意一层失败都**不阻断部署**，最坏情况是下一轮读不到清单 ⇒ 保守地
#     全量重写一次向量（宁可多写、不可少写）。该文件已进 .gitignore
#   详见 docs/04-integration-guide.md §7 与 docs/03-parity-testing.md §7.29

# 前端热更新开发（后端另起在 3000；/api 由 vite 代理，/tools 由 vite 自己从 public/ 静态出）
npm run dev:web         # → http://localhost:5273


# 向量质检（/api/vector-qa/*，Phase 4）：任务根目录默认落在 <data-dir>/vector-qa/tasks
VECTOR_QA_DATA_DIR=/abs/vector-qa/tasks PORT=3000 \
  java -jar graph-builder-server/target/graph-builder-server-1.0.0.jar
#   VECTOR_QA_WORKER_JVM_ARGS（默认 "-Xshare:auto -XX:TieredStopAtLevel=1"）压子进程冷启；
#   VECTOR_QA_KILL_WAIT_MILLIS（默认 5000）是 SIGTERM 之后升级 SIGKILL 的等待。
#   计算跑在 fork 出来的子进程里（父死子亡看门狗 + 关停时 SIGTERM→5s→SIGKILL）：
#   systemd 的 TimeoutStopSec 要 > 10s（建议 60），详见 docs/04-integration-guide.md §5.7
# 单元测试（core 123 个测试类 / 1317 用例 + server 54 个测试类 / 466 用例 = **177 类 / 1783 例**）
#   ⚠ Windows 上 32 例因路径分隔符失败（core 6 + server 26），Linux/macOS 全绿
mvn -B test

# 双跑对拍（Node ↔ Java）：golden 已**冻结**并随仓提交（core 17 份 / server 12 份，在两个模块的
#   src/test/resources/parity/ 下），mvn test 直接读，不需要 Node 环境。
#   生成器 parity/*.js 已随 Node 版 graph-builder 仓废弃一并删除 ⇒ 平时不能重刷 golden。
#   ⚠ 例外已经发生**三次**：上游改了实现，冻结语料就成了错的期望值，比重刷更危险。
#     第一轮（4 个 commit）重刷 7 份，见 docs/03-parity-testing.md §7.25；
#     第二轮（3 个 commit：7b1d6c1 / 935125f / d4dfe35）重刷 3 份，见 §7.27；
#     第三轮（3 个 commit：b840d5e / e8ff8d2 / 4c13a11）重跑后 **0 diff**，见 §7.28——
#     ⚠ 0 diff **不是**好消息：那两处真改动都落在语料盲点（清理阶段假库恒空 / 最大库只 9 个顶点），
#     只能靠新补的 2 条 Java-only 行为测试兜住（台账 #236）。
#   ⚠ 生成器目前只在**仓外两处副本**里（/lqh/code/java/graph-builder-java/parity/ 与其工作拷贝
#     /tmp/gbpar/parity/，两份已不同步、/tmp 还不持久），且第二轮升级过假驱动 5 处
#     （否则重刷出来的 golden 会整体退化，台账 #230）。该放哪里见 §7.27 末尾。
#   对拍口径、台账 #26–#237 与漂移门禁的历史记录见 docs/03-parity-testing.md。
# 另一个例外是 NodeParityTest：它读**真实资产数据**现算，仍需要 Node 版那份 data/。
#   找不到真实文档时 6 例里有 1 例失败（documentDigestsMatchNode，断言「对拍不能空转」）⇒
#   上面的 server 466 例**含**这 6 例；
#   有数据时 6 例实跑全绿（含时钟的两条断言已按台账 #221 摘除，见 docs/03-parity-testing.md §7.24）。
mvn -pl graph-builder-server test -Dtest=NodeParityTest \
    -Dgraphbuilder.parity.dataDir=/path/to/graph-builder/data
```

### 验证状态

**JDK 17.0.20.1 / Maven 3.8.7**，`mvn -B test` **BUILD SUCCESS**，L1+L2 共 **1370 个用例全绿**
（**146 个测试类**：core 102 类 / 1006 + server 44 类 / 364）。
✅ 这是 **2026-11-11** 在本机的实测值；⚠ **2026-11-12 之后为 152 类 / 1420 例**
（core 105 / 1036 + server 47 / 384，含上游同步轮与 #229 的落盘修复），
**2026-11-13 之后为 154 类 / 1433 例**（core 107 / 1049 + server 47 / 384，
含上游同步轮 2 与三个新测试类），**上游同步轮 3 之后为 154 类 / 1435 例**
（core 107 / **1051** + server 47 / 384，无新测试类、+2 例非 golden 行为测试），
**Phase 4（vector-qa）合入之后为 188 类 / 2010 例**（core **131** / **1353** + server **57** / **657**），
**上游同步轮 4（`e6a6ce5` / `f07499e` / `e8b640e`）之后为 189 类 / 2031 例**
（core **134** 主类 / **132** 测试类 / **1374** + server **83** / **57** / **657**），
**台账 #297 / #298 之后为 185 类 / 1838 例**
（core **132** 主类 / **129** 测试类 / **1358** + server **83** / **56** / **480**；删掉 4 类 generate 对拍
与 `GenerateEndpointTest`，以及 2 份 generate golden / 6 例 503 代理场景 / 2 例 session-id 场景），
**下线 `/audit` 与 `/eval-dataset` 之后为 177 类 / 1783 例**
（core **131** 主类 / **123** 测试类 / **1317** + server **83** / **54** / **466**；删掉 7 个 eval 测试类、
2 个端点测试类与 3 份 golden，实测 6 + 26 例 Windows 路径失败均与本次删除无关），
见下表与 `docs/03-parity-testing.md` §1。
此前记的 1469 例 / 154 类是内网 ccbNewClient 信封删除
**之前**那一批的数字：那一轮删掉 12 个测试类、新增 3 个显式单测（`RoutedLlmClientTest` 10 例 /
`LlmRoutesTest` 9 例 / `JsUrlTest` 6 例），当时开发机上没有 JDK 与 Maven、只做了静态推算
（146 类 / 约 1370 例），现已实跑坐实——推算与实测一致。删除清单见
`docs/01-module-mapping.md` 顶部那段与文内各 🗑 行，验证面的变化见 `docs/03-parity-testing.md` §1。
其中 `NodeParityTest` 的 6 例要在**真实资产数据**上现算，靠从 cwd 逐级向上找
`<ancestor>/graph-builder/data` 定位；找不到就整组**跳过而非失败**（⇒ 没有那份数据时 server 是
358 通过 + 6 跳过，总数 1364）。本机有数据 ⇒ 6 例**实跑全绿**：原先在有数据的机器上恒红的两条
含时钟断言（`documentDigest` / `normalizedSha256`）已按台账 **#221** 摘除，其余 20 条照旧对拍
（口径与判据见 `docs/03-parity-testing.md` §7.24）：

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
mvn -B test
```

| 项 | 状态 |
| --- | --- |
| `graph-builder-core` 编译 + 测试（**131** 主类 / **123** 测试类 / **1317** 用例） | ✅ 已实测通过（2026-11-17，`mvn -B -o test -pl graph-builder-core,graph-builder-server`；⚠ Windows 上 6 例路径分隔符/数值格式失败，Linux/macOS 全绿） |
| `graph-builder-server` 编译 + 测试（**83** 主类 / **54** 测试类 / **466** 用例） | ✅ 已实测通过（同上，2026-11-17），走真实 Spring Boot + POI + PDFBox + MINA SSHD 依赖。⚠ `NodeParityTest` 的 6 例里 **1 例失败**（`documentDigestsMatchNode`：本机 Node 版 `data/` 里没有真实文档，见上），其余 5 例通过；⚠ Windows 上另有 26 例路径分隔符/临时目录失败 |
| `mvn -o -DskipTests clean package` | ✅ 已实跑 BUILD SUCCESS（**含 `repackage`**，⚠ **2026-11-14 Phase 4 合入之后复跑**：`mvn -B -o -DskipTests clean package`）：fat jar **46295615 字节 ≈ 44.2 MiB**，`Main-Class: …loader.launch.JarLauncher` / `Start-Class: …GraphBuilderApplication` / 内嵌 **49** 个依赖 jar 与 loader 类均已校验。✅ **Phase 4 的 R2 硬前置也已复核**：`PropertiesLauncher.class` 随默认的 `JarLauncher` 布局一起打进了 jar、`VectorQaWorkerMain.class` 在嵌套的 `BOOT-INF/lib/graph-builder-core-1.0.0.jar` 里（该 jar 含 **130** 个 `vectorqa` 类）⇒ `ForkedJvmVectorQaWorker` 那条 `java -cp <自身 jar> -Dloader.main=… PropertiesLauncher` 命令照抄可用、不需要改 pom。历史上缺的**不是**编译期依赖，而是 `spring-boot-maven-plugin:3.3.5` 的 **`repackage` goal 自己要拉的七个构件**（`spring-boot-loader-tools` / `spring-boot-buildpack-platform` / `maven-common-artifact-filters` / `plexus-build-api` / `micrometer-observation` / `maven-shade-plugin` / `plexus-utils`），现已补齐进本地 `~/.m2`。该插件收在**默认激活**的 `boot-jar` profile 里 ⇒ 换机器缺件时仍可用 `mvn -o -DskipTests -DskipBootJar package` 出普通 jar |
| fat jar 启动自检（`--spring.main.web-application-type=none`，不绑端口） | ✅ 已实跑：`Started GraphBuilderApplication in 2.3s`，`StartupReconciler` 正常读到 `data/`；默认 `data-dir=data` 按**进程工作目录**解析已验证（换 cwd 即换目录） |
| 前端 `npm run build:web` | ✅ 已实跑：`tsc && vite build`，**4671** 模块，产出 `web/dist`（含 `tools/graph-intent-visual.html`）。⚠ **2026-11-16 上游同步轮 4 之后复跑**（`web/src/api/orgGraph.ts` 与 `AssetDetailDrawer.tsx` 取自上游原文，模块数 4670 → 4671） |
| 前端同源托管（`WebStaticConfiguration` + `SpaResourceResolver`） | ✅ 18 个新用例覆盖注册面与出内容面（沙箱禁 socket，用 `MockHttpServletRequest` 压 `ResourceHttpRequestHandler`，不绑端口）；⬜ 浏览器实跑未验，需在有 socket 的环境起服务 |
| `/api/vector-qa/*`（**19** 个端点） | ✅ **Phase 4 已移植**：`VectorQaController`（类级 `@RequestMapping(VectorQaRouter.PREFIX)` + 方法级 `{"", "/**"}`）把整条前缀交给 `VectorQaRouter`，`OPTIONS` 由 `VectorQaOptionsFilter` 在进 `DispatcherServlet` **之前**收回 router（**204 + 三条 CORS 头**）。回归钉：`VectorQaRoutesEndpointTest` / `VectorQaControllerTest` / `VectorQaControllerMappingTest`（钉注册路径）/ `VectorQaOptionsFilterTest`（钉 Servlet 派发面）/ `VectorQaMaintenanceTest`（钉关停双路径）+ core 侧 24 个 `VectorQa*Test`，三份 golden 随仓提交。⬜ **V9 仍未做**：真机 HTTP 冒烟 ①–⑨、`§5` 关停面与 nginx 灰度切换都要有 socket 的宿主机，照 `V9-host-runbook.md` 跑。⚠ 前端 `web/src/pages/VectorQa/*` + `web/src/api/vectorQa.ts`（2279 行）按**契约冻结**处理，**一行未改** |
| 内置模板启动播种（`BuiltinTemplateLibrary`） | ✅ 已实跑：空 `DATA_DIR` 起服务 → 日志 `模板库 补 1 个 / 已有 0 个：[template.intent.v4.json]`，再跑一次 `补 0 个 / 已有 1 个`（幂等）；拷出件与仓内源 md5 相同（`f36eee01…`，四份副本全一致） |
| 默认模板 key（`DEFAULT_TEMPLATE_KEY`） | ✅ 5 个用例钉住两侧：默认关闭时 400 `TEMPLATE_REQUIRED` 文案逐字不变；开启后 key 拼错是 404 而非静默降级。⚠ **默认关闭**，开启即刻意偏离 Node（见 `docs/01-module-mapping.md` §6） |
| 外置配置 `config/config.yml`（`spring.config.import`） | ✅ 已实跑六组：cwd 放 `.env` **不生效**（Spring Boot 不读 `.env`）；覆盖顺序为 `--key=value ＞ 真环境变量 ＞ config/config.yml ＞ jar 内默认`；`optional:` 保证文件缺失照常启动。样例文件已端到端验过（取消注释 `DATA_DIR` 后数据目录随之改变）。此改动后全量 1469 用例重跑仍全绿 |
| L3 端到端 HTTP 对拍 | ⬜ 未执行，需 Node 版与 Java 版并行起服务 |
| 语料漂移门禁 `parity/verify-goldens.sh` | 🗑 **已随 `parity/` 删除**，golden 转为冻结语料、不再做漂移校验。历史：删除前实跑 **22/22 个生成器逐字节复算相同**（含 `auditstream` 49s 重算，md5 仍 `55c3ad61…`），详见 `docs/03-parity-testing.md` §3.25、台账 #219；⚠ **Phase 4 各批次台账里引用的「一致 23 · 漂移 0 · 跳过 4」是在迁移工作区跑的**（那边 `parity/` 还在，且新增了 `vectorqa` 生成器：V2b 起一次写两份 golden、V7 起加 `--routes-out` ⇒ 一次写三份）；**本仓没有 `parity/` ⇒ 复算不了**，三份 vector-qa golden 以冻结语料的形式随仓提交（`graph-builder-core/src/test/resources/parity/vectorqa-golden.json` 与 `graph-builder-server/src/test/resources/parity/vectorqa-{workbook,routes}-golden.json`），详见 `docs/03-parity-testing.md` 开头那段说明 |

Surefire 与 Spring Boot 构件已在本地 `~/.m2`，早期那套「`javac` + 39 个 Spring stub +
自建 40 行 JUnit 启动器」的离线脚手架已废弃，`web/` 层与启动类现在随 `mvn -B test`
一起真实编译。**每轮的正规验证命令就是 `mvn -B test`。**

编译与测试过程中发现并修掉的问题（含 6 个编译错误、以及若干只有实跑才暴露的语义缺陷）
逐条记在 `docs/03-parity-testing.md` §7 的 #26–#297。

## 目录

```
graph-builder-java/
├── pom.xml                     parent: com.graphbuilder:graph-builder-parent:1.0.0
├── graph-builder-core/         领域 + 纯计算，零 Spring 依赖（**131** 个类 + **123** 个测试类）
│   └── com.graphbuilder.core
│       ├── json/               Jackson 门面、JS 语义取值助手、ISO 时间戳
│       │                       + JsNumberNode（JS 数字字面量的 JSON 节点，批次 V2b）
│       │                       + JsObjectKeys（JS 对象**自有属性键**的枚举顺序，批次 V3b-2：
│       │                         数组索引键先出并按**数值**升序、其余保插入序、去重；
│       │                         isArrayIndex = 全数字 + 无前导零 + ≤ MAX_ARRAY_INDEX=2^32-2
│       │                         （规范**刻意排除** 2^32-1）+ 长度上限 10。⚠ **不属于 vector-qa**：
│       │                         JSON.stringify 按这个顺序写键而 ObjectNode 保插入序 ⇒
│       │                         键集来自**用户数据**时两侧必然分叉，台账 #236 的纪律 12
│       │                         只解决了语料侧。首个调用方是 VectorQaTextChecks，
│       │                         第一个非 vector-qa 的调用方应当直接复用）
│       ├── text/               localeCompare 的等价实现（排序口径）+ 严格 CSV 解析
│       │                       + JS 数字口径（JsNumbers）+ SheetJS SSF 渲染引擎（SheetJsFormat）
│       │                       + URI 组件编码（UriEncoding，2C-2b-1 从 server/web 下移）
│       │                       + WHATWG UTF-8 解码（JsUtf8，批次 V2a：Node 的
│       │                         Buffer#toString('utf8') 与 JDK 在代理区上替换粒度不同，台账 #227）
│       ├── error/              错误码表 + 业务异常 + JsErrorName（让日志里的 error.name /
│       │                       errorCode / statusCode 长成 Node 那个样子，而不是 Java 类名）
│       ├── logging/            统一日志（上游同步轮，← tools/logger.js）：AppLog 的行格式 /
│       │                       级别阈值 / 凭据脱敏 / 超长截断与折叠 / errorFields 键序 /
│       │                       install+installLevel 两个宿主接管接缝，AppLogger 的四级别三重载
│       │                       + timer（durationMs 恒排第一）。⚠ 行格式即 golden 契约
│       ├── model/              图文档视图 + 内容摘要
│       ├── template/           X6 模板校验器 + 模板驱动校验器（两关校验）+ 边属性白名单
│       ├── quality/            规则注册表 / 扫描引擎 / 五维评分 / 豁免存储 / LLM 语义质检 / 扫描缓存 / 增强提议
│       │                       + 缺口填充与确定性实体消解（GraphQualityTools，批次 3B-1：
│       │                         占位符真值表 / 名称归一 / 缺口采集 / prompt 拼装 /
│       │                         回包解析 / 白名单套用 / 重复合并，七个纯函数）
│       │                       + AI 质检（批次 3B-2，五个类）：GraphAudit（AUDIT_LIMITS 13 常量
│       │                         / 内容索引 / 18 类确定性 finding / merge / parse）、
│       │                         AuditPrompt（preamble + 节点边行 + focus 三段拼装、
│       │                         小图 / 分批 / 全局三种 prompt）、AuditPartition（大图切片）、
│       │                         PartitionedAudit（分批并行 + 跨批汇总编排，注入式
│       │                         Sleeper/executor）、AssetRules（模板派生的资产业务规则）
│       ├── review/             审核会话存储（创建 / 统计 / 决策归约 / 列表与淘汰）+ 审核应用（补丁 / 重投影 / 复检）
│       ├── source/             源模型规范化与摘要 + 行化（toRows）与图谱反推（fromGraphDocument）
│       │                       + 源表导出规划（SourceExcel，只产 AOA 不产字节）+ 文档解析（DocumentParse）
│       │                       + 场景素材收集与向量化（SceneMaterials）
│       │                       + 表格与路径导入（批次 3D-1b：fromRows / fromPathRows / validate /
│       │                         normalizeColumnMap，含 JS 宽空白集的 jsText 口径）
│       ├── projection/         语义投影与语义摘要 + ID 树映射（buildDocumentFromIdTree / 列检测）+ 确定性投影 project()
│       │                       + 路径前缀建树（批次 3D-1b：buildDocumentFromPathTree，
│       │                         路径首现序建行 → 节点 ID / 边 ID / 能力表 / 九键 stats）
│       ├── triage/             文档分诊：确定性画像 / 表头-模板匹配 / 裁决矩阵 / 相关性归一
│       ├── deploy/             部署差异（增量 vs 全量的决策依据）
│       │                       + 部署编排（GraphDeployer：素材向量化一次 → 逐目标导入 + 进度事件流）
│       ├── query/              已发布版本的内容检索与版本对比
│       ├── http/               出站传输 SPI（HttpTransport）+ 传输异常 + 远端错误（RemoteServiceException）
│       │                       + JsUrl（端点归一化：origin / 默认端口 / IPv6；原在 llm/offline 包，随内网信封删除上移到此）
│       ├── vector/             向量库：Milvus REST 客户端 + MilvusStore + Neo4j 原生向量 + provider 注册表
│       ├── embedding/          语义向量化：端点路由（qwen / siliconflow / maas）+ sha256 磁盘缓存与攒批
│       ├── backend/            图后端 SPI + 注册表 + 顶点/边 ID 规则 + 部署的确定性内核
│       │                       （TreeRows 树行/场景行/向量行、DeployClosure 闭合校验、
│       │                         GraphServerBaseline 图库读回还原）
│       │                       + HugeGraph 协议层（HugeGraphClient REST/Gremlin、HugeGraphSchema 演进）
│       │                       + 两个后端主体（HugeGraphBackend 全流程、Neo4jBackend 写入主体、
│       │                         GraphBackends 注册表）
│       │                       + Neo4j 传输 SPI（Neo4jDriver）+ HTTP tx 实现（Neo4jHttpDriver）
│       │                       + 内容级闭合校验（上游同步轮 2，← property-registry.js /
│       │                         content-check.js）：PropertyRegistry 属性登记表
│       │                         （written / deprecated / managed / sceneCleanupKeys）、
│       │                         ContentCheck 内容比对（标题 / Scene 字段 / SceneText 文本 /
│       │                         HAS_SCENE·HAS_TEXT·关系边端点身份，两后端与预演共用）
│       │                       + 增量闭合加固四件套（上游同步轮 4，← content-hash.js /
│       │                         closure-hash.js / deploy-manifest.js / vector-closure.js）：
│       │                         ContentHash 213 行（逐内容摘要：normalize → canonical → sha1 前 16 位，
│       │                           undefined ≡ null、数字走 JsNumbers.toString、字符串 jsTrim）
│       │                         ClosureHash 626 行（哈希字段白名单 + 期望/实际摘要逐 ID 比对，
│       │                           FunctionNode / Scene / SceneText / 关系边四类各一份；
│       │                           ⚠ 系统字段与结构字段**不进**哈希，否则 updated_at 每轮都漂）
│       │                         DeployManifest 809 行（部署清单两层：L2 图库 DeployMeta 顶点权威 +
│       │                           L1 data/deploy-manifests.json 兜底；embeddingFingerprint /
│       │                           decideVectorRewrite 的 reason 码矩阵 / countBusinessEdges
│       │                           ——⚠ 边数**只数**层级边 + same_as + confusable_with，
│       │                           多算 HAS_SCENE 锚定边会让增量永久降级全量）
│       │                         VectorClosure 405 行（Milvus 标量逐 pk 对账 + 向量新鲜度余弦抽样
│       │                           + 多余属性检测；对应 hugegraph 部署序列新增的 reconcile 阶段）
│       │                       ⚠ DeployClosure 同步扩成五类独立灰度检查（1272 行）、
│       │                         PropertyRegistry 补 HASH_EXCLUDE / STRUCTURAL_KEYS / FIELD_ALIAS /
│       │                         hashFields / allowedPropKeys（277 行）
│       ├── extract/            长文分块与摘要（批次 3D-1a）：ExtractChunker 的 JS 全保真分块
│       │                       （真值判定 / 规范数组下标 / slice 的 ToIntegerOrInfinity /
│       │                         bestCut 的字符串拼接 / 列表正则第二个分支无 ^ 锚）
│       │                       + ExtractDigests 的断点缓存文件名摘要
│       │                       + GraphExtractor 抽取引擎 3747 行（批次 3D-2a + 3D-2b，
│       │                         Node tools/graph-extractor.js 的 30 个方法全量移植：
│       │                         23 个确定性方法 + 7 个出网方法；日志走可注入 LogSink，
│       │                         退避 / 时钟 / worker 池是三个构造参数接缝）
│       │                       + RoutedExtractorLlm 193 行（把抽取通道接到 LLM 路由：
│       │                         公网 OpenAI 兼容单通道；原内网信封通道已删除，
│       │                         见 docs/01-module-mapping.md 顶部那段清单）
│       ├── review/             节点评审（批次 3E-1）：NodeReview 510 行（字段行 / 模板字段定义 /
│       │                         prompt 组装 / 审核 ID 种子 nr-+sha1().slice(0,12)）
│       │                       + NodeReviewText 190 行（文案常量层，原由 emit-nodereview-text.py
│       │                         机器生成；生成器已随 parity/ 删除 ⇒ 现为**冻结**的逐字契约，
│       │                         要改只能手工比对 Node 原文）
│       ├── llm/                LLM SPI（LlmClient / LlmRoute）+ 路由注册表（LlmRoutes：
│       │                       17 条内置 + 自定义网关，四级链，键序即契约）
│       │                       + env 驱动的默认实现（RoutedLlmClient：公网 / 自定义网关
│       │                       两种模式一个入口；原第三种「内网信封」已删除）
│       └── vectorqa/           向量质检域（Phase 4）：VectorQaIds / VectorQaStore / VectorQaVectors /
│                               VectorQaJsonl（批次 V1a 存储层）+ VectorQaSheet / VectorQaConfig /
│                               VectorQaTexts（批次 V1b 文本抽取层）+ VectorQaWorkbook / VectorQaCsv /
│                               VectorQaTextFormatException（批次 V2a：workbook.js 的 CSV 通道
│                               与 summarizeSheets / getSheet 两个纯函数；CSV 那 577 行复刻的是
│                               **SheetJS 在 {type:'string', raw:true} 下会怎么走**，不是「一个 CSV
│                               解析器」，四层分发逐层对应 xlsx.js 的 readSync / read_plaintext /
│                               parse_xlml / PRN.dsv_to_sheet_str）
│                               + VectorQaBinaryFormats（批次 V2b：**firstbyte 的 buffer 支**
│                               + readSync 的分发 switch + isPoiReadable 判定。⚠ 与 V2a 的
│                               VectorQaCsv 首字节分发**不是同一套**：readCsv 是 type:'string'
│                               ⇒ 看 bstrify **之后**的字节，readWorkbook 是 type:'buffer'
│                               ⇒ 看**原始**字节，于是 0xD0 / 0xFF / 0x89 三支只在这里可达，#230）
│                               + VectorQaMaths / VectorQaDataset（批次 V3a：checks.js 的**数值核**
│                               ≈110 行 Node → 572 行 Java。VectorQaMaths 384 行 = 九个纯数值函数
│                               （cosineToRows / cosineOfRows / normalizeVector / quantile /
│                               describeSorted / describeValues / makeFineHistogram /
│                               histogramIndex / round4）+ 五个常量（EXACT_PAIR_LIMIT=30M /
│                               HIST_BIN=0.02 / HIST_BINS=100 / FINE_BINS / FINE_SCALE）+
│                               Stats（八键，toJson() 是 **API 形状**：JSON 数字、NaN/Inf→null、
│                               -0.0→0）与 FineHistogram 两个值类型；VectorQaDataset 188 行 =
│                               buildDataset：float32 读入 → **float64** 归一化 → items/records/names，
│                               三条报错文案逐字照抄。⚠ 六条红线：范数累加**先 float→double 再乘**、
│                               !(n>0) 的三值语义（NaN 同落这条）、余弦**每次内积后**就夹取、
│                               quantile 是 numpy 线性插值口径且空数组返 null、round4 的
│                               **乘除顺序不许换**（#234）、histogramIndex 返回 **double 不是 int**）
│                               + VectorQaEquivalence / VectorQaRunParams / VectorQaChecks
│                               （批次 V3b-1：checks.js 里**「不碰数据集」的前置纯函数**
│                               ≈166 行 Node → 1060 行 Java。VectorQaEquivalence 370 行 =
│                               equivalenceIndex（传递闭包**共享同一个 Set 对象**，成员序 ≠ 键序）/
│                               groupOf（未命中返回**只含自己的单元素集合**；eqIndex 为 null 时
│                               **刻意不兜底** ⇒ NPE，对齐 Node 的 TypeError）/
│                               parseEquivalenceText + Parsed（knownIds 是**三态**：undefined/null
│                               跳过、**空集合照样检查**；分隔符集是 ；;，,、 **加 JS 的 \s**
│                               ⇒ 复用 JsonValues.isJsWhitespace；未知 ID 汇总成**一条**告警
│                               **追加在最后**，最多 20 个 + " …"）/ suggestEquivalenceByName
│                               + Group + Suggestion（**两个重载**：JsonNode 与 List<IdRecord>，
│                               产物必须一致；sameName 数的是**组数**不是 ID 数）；
│                               VectorQaRunParams 327 行 = normalizeRunParams + RunParams
│                               （**15 字段按 Node 对象字面量序**）+ Result + splittableColumns
│                               + PARAM_KEYS + 五条 ERROR_* 文案 + 私有的 intIn / numIn / pick
│                               （⚠ intIn 与 numIn 对 null/''/boolean 的处理**相反**；越界一律
│                               **回落默认值**而不是夹取；minQueries 的默认值**就是 null**
│                               ⇒ intIn 的 fallback 必须显式装箱，#240；pick 的过滤方向是
│                               **配置 → 入参** ⇒ 产物顺序恒为字段序，红线 #18）；
│                               VectorQaChecks 363 行 = AGGREGATES / STATUS_LABELS + 四个 STATUS_* /
│                               nearestCombos + Combo（kinds.length > 1 才有第三段、**不去重**）/
│                               rankIds + Scored + Ranked（max/maxJ **冻在条目创建那一刻**；
│                               ID 平票兜底是 **UTF-16 码元序**且**压过** Map 插入序；
│                               Array.prototype.sort 把 NaN 比较结果当 **+0** 且稳定）/
│                               compareFor（Node 侧**模块私有**，vote 模式的 || 对 **0/-0/NaN
│                               都短路**）/ judge + Verdict（-0 === 0 判「无法区分」、
│                               **NaN 落「误判」**、rank 只数**组外**条目、not_evaluable 时
│                               **bestOther 照给**）/ topList + TopEntry（slice(0,-1) 是
│                               「**去掉末尾一条**」而不是空表）。⚠ runChecks 那半边见下）
│                               + VectorQaTextChecks（批次 V3b-2：checks.js 的**文本体检**
│                               ≈78 行 Node → 420 行 Java（**≈6.9×**，六批里最高）。
│                               textChecks + PLACEHOLDER_RE（[XxＸｘ]{2,}，⚠ 存的是**正则文本**
│                               PLACEHOLDER_PATTERN，好与 golden 的 placeholderReSource 直接比字符串）
│                               + 八个 record（Result / Summary / MissingRow / MissingCount /
│                               ThinRow / ThinSummary / PlaceholderRow / PlaceholderSummary）
│                               + shortLabel + 七个 REASON_* / LABEL_* 文案常量。⚠ 六条口径：
│                               fieldMissing 的行序是**字段优先**、缺失判据是**真值**（0 算缺失、
│                               负数算有）；otherTexts 数的是**全部**文本条数（名字里的 "other"
│                               是误导）；kindOf **后写胜**且**只经占位词行可观测**；占位词行
│                               **无条件**产出、**不过** thinSet、**先于**文本扫；长度是
│                               **UTF-16 码元数**（代理对算 2）+ **严格 <**；命中列取 t.fields 的
│                               **第一个**（不是 config 序）。⚠ short 是 Java 保留字 ⇒ 组件名
│                               shortRows、JSON 键仍写 short；records == null 必须**抛 NPE**
│                               （对齐 Node 的 TypeError），不许兜成空表）
│                               + VectorQaPairs（批次 V3b-3：checks.js 的**易混淆 ID 对与判定汇总**
│                               ≈237 行 Node → **1399 行** Java（**≈5.9×**）。七个函数
│                               buildPairs / summarizeJudged / byIdAccuracy / idTierOf /
│                               idTierLabel / idHealth / wrongByRank + 十六个 record
│                               （LooRow 21 键 / PairRow 18 键 / Evidence 12 键 / PairSide 4 键…）
│                               + 九个常量面 + Judged / Identified 两个鸭子类型接口。
│                               ⚠ 七条口径：三级分层互斥且按 beyondTopK → second → withinTopK
│                               优先；四类证据各有自己的符号方向，lowMargin 的 null margin
│                               **排最前**；conflict 的 key 是 kinds.join("/")（≥2 元素才分得开）；
│                               _sort 是**五级**排序键、排完就 delete；summary 里**只有**
│                               lowMarginMax 过 round4，两个 pct **原样回显**；
│                               pairLowMarginPct 的区间是 **[0,50]** 而不是 [0,100]；
│                               idHealth 的 confused 插入序**不是** ID 升序时产物就变。
│                               ⚠ 台账 #249：bestOtherId 非空时 bestOtherKinds 必须非 null，
│                               否则 Node 抛 TypeError、Java 抛 NPE，**不许兜**；
│                               ⚠ 台账 #250（本批抓出的**真实移植缺陷**）：ConflictTally 的
│                               count 初值一度是 1 而循环里又无条件 ++ ⇒ 冲突列每种组合整体多 1，
│                               **保序缺陷、只有逐字全比才抓得住**。
│                               ⚠ 本段**不需要** JsObjectKeys：键来自用户数据的容器在 Node 侧
│                               全是 Map（恒插入序），唯一的普通对象 idHealth().tiers
│                               键来自常量 ID_TIERS ⇒ 全用 LinkedHashMap）
│                               + VectorQaChecks（批次 V3b-4：checks.js 的**库内质检主体**
│                               ≈300 行 Node（runChecks 288 行 + openMatrixWriter +
│                               SEVERITIES / SEVERITY_LABELS）→ **1390 行** Java（**≈4.1×**，
│                               363 → 1390）。runChecks 的**三个重载**（两参 / 四参 /
│                               五参带 exactPairLimit——第五参就是近似分支的对拍缝）
│                               + 21 个 record（Summary 八键 / Details 十一张表 /
│                               NearestRow 13 键 / LooColumn 17 键 / OutlierRow 14 键…）
│                               + SEVERITIES / SEVERITY_LABELS / METHOD_EXACT /
│                               METHOD_HISTOGRAM 四个常量面 + jsCompare / isTruthy /
│                               orEmpty / countTrue / nullableNumber 五个 JS 语义件。
│                               ⚠ 七条口径：`s > intraMedian` 在 median 为 **null** 时比的是
│                               `s > 0`（JS 把 null 折成 0）而**不是**跳过统计；kindOf 取不到
│                               或取到空串都退回列名；rate（`evaluated ? misses/evaluated
│                               : null`）与 belowMin（`minQueries ? counts.below_min : null`）
│                               都是 **JS 真值判据**（0 也算假）；离群分级用 round4 **之后**
│                               的 gap、两级三元链都是 `>=`，而排序比较器必须用 jsCompare
│                               （NaN 当 0）而**不是** Double.compare；looWrong 是**三态**
│                               （key 是 `id + NUL + text`）、inLooWrong 只数**严格 true**；
│                               summary.pairs 的 `ids` 在**最前**、outliers 的三个派生键恒在
│                               **最后**（Node 是事后赋值 ⇒ Java 用 OutlierDraft 中间态）；
│                               矩阵文件是 BOM 一次 + CRLF + toFixed(6) + tmp→改名原子落盘）
│                               + VectorQaMatrixWriter（批次 V3b-4：openMatrixWriter 的
│                               **157 行**落地——row / close / abort 三个动作、JsNumbers.toFixed
│                               的 6 位小数口径、csvCell 转义、写 `.tmp` 再改名）
│                               + VectorQaCsvExport（批次 V3b-4 只装 `csvCell`、**45 行**；
│                               批次 V3b-5 补齐 **CSV 导出面**：`checks.js:975–:1026` 的
│                               **52 行 Node** → 45 → **668 行**（新写 **623**，**≈12.0×**，
│                               是 vector-qa 迄今分母最小、倍率最高的一批）——`toCsv` /
│                               `DETAIL_COLUMNS`（**11 张表 / 101 列**，⚠ 不是「十张」，见台账
│                               #254）/ `BY_ID_COLUMNS`（**10 列**）/ `pct` / `directionText` /
│                               `conflictText` / `evidenceText` + 一个 `Column` record
│                               （`plain` / `getter` 两个工厂 + `hasGetter`，对应 Node 的
│                               `c.length > 2`）。⚠ 七条口径：**列序就是契约**（前端按列序渲染，
│                               101 列的 `[key, label, 有无 getter]` 三元组逐列钉死）；`pct` 把
│                               nullish 折成**空串**而不是 `null`、非空值**原样返回**（数字仍是
│                               数字）；`conflictText` **长度 1 走另一支**（`a ↔ b`，不带
│                               「（N 组）」）而长度 0 是**空串**（不是 `无`）；`evidenceText`
│                               **两种格式**（`identical` 用中文冒号 + `kinds.join("/")` 且
│                               **不出现得分**，其余是 `[typeLabel·column] …（ownScore vs
│                               otherScore）`，`column` 走**真值**判断、得分是**模板插值**
│                               ⇒ `null` 写字面量 `null`）；`toCsv` 的 BOM 只在开头一次 +
│                               行尾**恒 CRLF**（最后一行也有）+ 表头取 `label` 且**照样过
│                               `csvCell`**；`get ? get(r) : r[key]` ⇒ getter 非空时同名字段
│                               **整个被忽略**（同表允许重复 key）；`looById` 是
│                               `['column', ...BY_ID_COLUMNS, …]` 的**展开**（Java 用 `lift`
│                               抬上来，**不是抄第二份**）⇒ **红线第 10 / 11 条到此关闭**、
│                               **`checks.js` 整文件清零**。⚠ 类名不能叫 VectorQaCsv——
│                               V2a 已占用那个名字（语义相反：那是**读入**方向的 `readCsv`））
│                               + VectorQaEvaluate（批次 V4：`evaluate.js` 的 **161 行代码**
│                               （整文件 172 行）→ **1013 行**（**≈6.3×**）——`parseTestset` /
│                               `runEvaluate` / `rejectionSweep` 三个函数 + evaluate 自己那张
│                               `DETAIL_COLUMNS`（**3 张表 / 35 列**：oos 15 / oosById 11 /
│                               oosReject 9）+ `TestRow` / `Testset` / `TestsetStats` / `EvalRow` /
│                               `RejectRow` / `Rejection` / `EvalSummary` / `EvalDetails` /
│                               `EvalResult` / `Opts` 十个 record 与 `Rejectable` 一个接口。
│                               ⚠ 六条口径：`oosById` 的前 **10 列直接复用** V3b-5 的
│                               `BY_ID_COLUMNS`（**同一批 `Column` 实例** ⇒ 改一列两张表一起变，
│                               且**不需要** `lift`——行类型同为 `IdAccuracy`，这正是它与
│                               `checks.DETAIL_COLUMNS.looById` 的区别）；`top1Score` 取的是
│                               **`.max`**（第一名 ID 的最高余弦）而**不是**聚合分 ⇒ 缺省与
│                               `topkMean` 聚合下两者全等、**`vote` 聚合下分道扬镳**；
│                               `rejectionSweep` 的 `f1` 走**真值**判断（`precision ? … : 0` ⇒
│                               `p = 0` 与 `p = null` **都**给 `f1 = 0`）且分母是
│                               `precision + recall || 1` 的 JS `||` 兜底；`expectedIds` 的
│                               `split` 用 **`-1`** 语义（尾随空串要留、随后被 `filter` 丢掉）；
│                               `toCsv` **不在本类**——`detailCsv` 委托 `VectorQaCsvExport.toCsv`，
│                               为此 `joinTopk` 由 private 放宽成**包内可见**（⚠ 有意为之，
│                               测试类钉住）；`summary` 的 21 个键里 `excludedExpected` **紧跟**
│                               `rank` 之后（负样本那 17 个键没有它）⇒ **红线不新增也不关闭**、
│                               **`evaluate.js` 整文件清零**）
│                               + VectorQaEmbed / VectorQaException / VectorQaEmbeddingPort /
│                               VectorQaEmbeddingAdapter（批次 V5：`embed.js` 的 **103 行代码** →
│                               **766 行 / 4 个类**，分段向量化 + 断点续跑 + 取消；
│                               `VectorQaEmbeddingPort` 是**三方法**只读接缝，
│                               `VectorQaEmbeddingAdapter` ~~尚未装配~~ ⇒ ✅ **批次 V7 已注册成
│                               `vectorQaEmbeddingPort` Bean**，宿主可整体换成自己的向量网关）
│                               + VectorQaWorker（批次 V6：`worker.js` 的 **105 行** → **321 行**，
│                               「进程内一次完整运行」的编排骨架——三处错误文案 / `running` 快照 /
│                               `done` 与 `failed` 终态的**键序** / 11 张明细 jsonl 的写盘循环 /
│                               进度节流的严格 `>` / `matrixFile` 的三值逻辑（**红线 #12**）。
│                               ⚠ Node 的四个「进程级钉子」收成 `Options` 的 `pid()` /
│                               `channel()` / `onRunWrite()` / `millis()` 四个接缝，
│                               这才让 52 例语料能在**测试 JVM 内**复现一次完整运行）
│                               + VectorQaWorkerMain（批次 V6：`worker.js` 的 CLI 那一半 →
│                               **273 行**，可执行 `main`：用法守卫 / 退出码 **0 / 1 / 2** /
│                               「父死子亡」看门狗。⚠ `ParentRef(pid, startedAt)` 必须在
│                               **启动时一次性抓**——父进程一死本进程立刻被 reparent 到 PID 1，
│                               事后再问 `parent()` 拿到的恒是 init（永远活着）、看门狗
│                               **永不触发**；`startInstant` 兼防 PID 复用）
│                               + VectorQaDetailRows（批次 V7，**177 行**（V8 把 `jsonValue` 抽成包内 seam ⇒ +8 行注释）：14 张明细表的
│                               「JSON 行 ↔ 具名 record」往返 + `display` 投影。⚠ 它要同时喂
│                               **三个**消费方——端点 12 的 `rows`、端点 13 的 CSV 导出、
│                               以及「库内 `VectorQaCsvExport.detailCsv` 与库外
│                               `VectorQaEvaluate.detailCsv` 必须逐字节相同」那条 round-trip 断言
│                               ⇒ 单独成类，否则 oracle 要在 server 测试里重拼一遍列定义；
│                               ⚠ `Json.convert` **吃不下** `toJson()` 直出的节点
│                               （`JsNumberNode` → `VALUE_EMBEDDED_OBJECT`），只吃
│                               `Json.write → Json.read` 之后的 ⇒ 明细行必须**先落盘再读回**）
├── graph-builder-server/       Spring Boot 服务层（**83** 个类 + **54** 个测试类）
│   └── com.graphbuilder.server
│       ├── config/             配置项 + 装配（**28** 个 @Bean，全部 @ConditionalOnMissingBean；
│       │                         ⚠ Phase 4 的批次 V6 / V7 / V8d 加了 **8** 个：vectorQaWorkerLauncher /
│       │                         vectorQaStore / vectorQaEmbeddingPort / vectorQaJobRegistry /
│       │                         vectorQaService / vectorQaRouter / vectorQaOptionsFilter /
│       │                         vectorQaMaintenance）+ 启动自检
│       │                       + 二进制解码的条件装配（@ConditionalOnClass POI / PDFBox）
│       │                       + SSH 隧道的条件装配（@ConditionalOnClass MINA SSHD）
│       │                       + 工作簿读取的条件装配（WorkbookReaderConfiguration，
│       │                         @ConditionalOnClass POI，批次 V2b。⚠ **刻意不并入**
│       │                         PoiDocumentExtractorConfiguration：两者产出的东西相反——
│       │                         xlsxTextExtractor 给渲染值 cell.w，workbookReader 给原始值 cell.v）
│       ├── store/              文件存储（注册表 / manifest / 草稿 / 版本 / per-asset 锁）
│       ├── service/            资产生命周期 + 资产维护 + 内容浏览 + 质量流水线 + 增强提议 + 审核工作台（决策与应用）
│       │                       + 文档解析与源表导出（DocumentParseService）
│       │                       + 部署目标解析与进度（DeployTargets / DeployProgressRegistry）
│       │                       + 部署写路径（DeployService 四端点 + SshTunnels 三通道状态机
│       │                         + ServerBaselineReader 增量基线回读 + DeployStepPlan 步骤计划
│       │                         （上游同步轮 4 起 hugegraph **十阶段**：prune 之后多一个
│       │                           reconcile「校准向量库标量」；neo4j 仍九阶段）
│       │                         + DeployOrchestrator 编排接缝）
│       │                       + 建图输入两端点（GraphToolsService，批次 3B-1：
│       │                         /resolve-entities 零模型 + /fill-gaps 原文取证补缺口）
│       │                       + 抽取地基（批次 3D-1a：ExtractCacheStore 断点缓存
│       │                         read/upsert/prune + ExtractProgressRegistry 进度表 30 分钟 TTL
│       │                         + ExtractService 门面 /extract-progress）
│       │                       + 分块抽取端点（批次 3D-3：ExtractService.extract 631 行，
│       │                         ID 直连 → 路径前缀降级 → LLM 分块抽取三条通道的编排：
│       │                         SourceModel 暂存、断点续跑、jobId 进度回调、全失败 502、prune）
│       │                       + SSE 流式审核（AuditStreamService，批次 3E-2：小图 full /
│       │                         大图 batched 两条路径逐帧推送，自己 catch 住一切异常 ⇒
│       │                         状态码恒 200，失败只靠 error / warning 事件表达）
│       │                       + 向量质检的 19 个端点（批次 V7 起，**五个类 / 3144 行**：V7 交付当时
│       │                         **2750**，之后 `VectorQaJobRegistry` 被 V8b/V8f/V8g 扩到 **1280**、
│       │                         `VectorQaMaintenance` 被 V8b/V8f/V8h 扩到 **296**、
│       │                         `VectorQaLogSink` 被 V8e/V8h 扩到 **99**）：
│       │                         VectorQaService（**1380 行**，19 个端点的**业务半**：
│       │                         上传 / 字段配置 / 意图 / 向量化 / 质检 / 明细 / 导出 / 矩阵 /
│       │                         测试集 / 等价清单 / 克隆 / 删除，⚠ `WorkbookReader` 用
│       │                         `ObjectProvider` 收口 ⇒ 宿主排除 POI 时上传类端点回**条件性 501**
│       │                         而不是启动就炸）+ VectorQaJobRegistry（**1280 行**，
│       │                         **两条全局串行队列** + 位置号 + 取消 + 删除 + 启动恢复；
│       │                         ⚠ 原计划的「两个 Runner」**没有独立成类**——那两半就落在这两条队列里，
│       │                         Node 侧本来就是同一个文件的模块级状态）+ VectorQaRouteException
│       │                         （**89 行**，`fail(code, message[, statusCode])`；⚠ Node 的第三个实参
│       │                         **缺席时落 JS 默认值**，Java 用重载复刻）+ VectorQaMaintenance
│       │                         （**296 行**，`startVectorQaMaintenance()`：启动 reconcile 一次 +
│       │                         每小时 prune；Node 的 `pruneTimer.unref()` 对位成**守护线程**；
│       │                         ⚠ **批次 V8b 起它还管父进程侧的关停保险**：`start()` 装
│       │                         `vector-qa-shutdown` hook、`stop()` **先取消在跑与排队的作业**
│       │                         再关定时器最后摘 hook，Node 侧**没有对位物**；
│       │                         ⚠ **批次 V8h 起它还管两条关停路径的先后顺序**：「关停轮次闩」让
│       │                         **后到那一路 join 先到那一路的完整一轮（含日志语句本身）**才返回，
│       │                         否则那行关停日志会写进已被 Spring 停掉的 logback）
│       │                         + VectorQaLogSink（**99 行**，⚠ 存在的理由是 golden 要**逐字比日志行**；
│       │                         **V8e** 起生产出口走 SLF4J，**V8h** 起 javadoc 据实写明
│       │                         「换了门面也**不**保证接收方那一刻还活着」）
│       ├── spi/                DocumentTextExtractor + XlsxWriter + WorkbookReader（批次 V2b）
│       │                       + DocumentTextExtractors（ObjectProvider 收口，零适配器也算正常状态）
│       │                       + SshTunnelTransport / SshTunnelSpec（SSH 本地端口转发 SPI，替代 ssh2）
│       │                       + ExtractEngineFactory（批次 3D-3：/extract 的抽取引擎接缝。
│       │                         GraphExtractor 是 final 的、无法子类化，而路由面对拍必须在
│       │                         「整个 GraphExtractor」这一层打桩 ⇒ 收成一个单方法 SPI）
│       │                       + VectorQaWorkerLauncher（批次 V6：vector-qa 后台作业的
│       │                         **fork 接缝**，`Run launch(taskDir, runId, listener)` 返回
│       │                         `Run{await / cancel / alive / stderrTail}` + `Listener.onMessage`；
│       │                         ⚠ **批次 V7 把 `Run` 面从 95 行扩到 148 行**：补
│       │                         `awaitExited(millis)` / `exit()` / `terminate()` / `destroy()` /
│       │                         `cancel()`，因为 `VectorQaJobRegistry` 要「SIGTERM → 等 5 s → SIGKILL」
│       │                         两级升级，而 V6 只有 `await()` 与 `cancel()`；
│       │                         两个常量 `KILL_WAIT_MILLIS = 5000` / `STDERR_CAPTURE_CHARS = 4096`
│       │                         由两个实现共用，⚠ **退出码常量不重复声明**、指向
│       │                         `VectorQaWorkerMain`，避免两处 0 / 1 / 2 各改一半）
│       ├── adapter/            LlmClient 的 OpenAI 兼容实现（properties 驱动，供宿主覆盖
│       │                       RoutedLlmClient）+ SimpleXlsxWriter（零依赖 xlsx 写出）
│       │                       + PoiXlsxTextExtractor（xlsx/xls，**批次 V2b 之后只剩 116 行**：
│       │                         单元建模已提出成下面三个包级类）+ PoiDocxTextExtractor（docx）
│       │                       + PdfBoxTextExtractor（pdf）
│       │                       + SheetJsCell / SheetJsRange / SheetJsGrid（批次 V2b 从
│       │                         PoiXlsxTextExtractor.Grid 提出的三个包级类，两个 extractor
│       │                         与 PoiWorkbookReader **共用一份单元建模**；提出后 2D-2 的
│       │                         docparse golden md5 逐字节未变）
│       │                       + PoiWorkbookReader（WorkbookReader 的默认实现，批次 V2b：
│       │                         取**原始值** cell.v，与 PoiXlsxTextExtractor 取渲染值相反）
│       │                       + JdkHttpTransport（java.net.http 出站传输，Milvus / HugeGraph / embedding 共用）
│       │                       + MinaSshTunnelTransport（Apache MINA SSHD，SshTunnelTransport 的默认实现）
│       │                       + GraphExtractorEngineFactory（ExtractEngineFactory 的默认实现：
│       │                         new GraphExtractor(options, RoutedExtractorLlm)，零新增依赖）
│       │                       + ForkedJvmVectorQaWorker（VectorQaWorkerLauncher 的默认实现，
│       │                         批次 V6 **371 行** → **V7 扩到 416 行** → **V8b 418 行**（只改注释：
│       │                         关停 hook 的落点写成 `VectorQaMaintenance`）（补 `sentSignal` 记录与
│       │                         `signal(name, forcible)` 的「对已退出进程发信号是空操作」口径）：
│       │                         `java -cp … PropertiesLauncher` 起子 JVM。
│       │                         ⚠ **fat jar 判据要往 jar 里看一眼**——不只看「单个条目 + `.jar`」，
│       │                         还要能读到 `PropertiesLauncher.class` 条目，否则 surefire 的
│       │                         `surefirebooter*.jar` 也是「单个 jar」，会拼出一条
│       │                         `ClassNotFoundException` 的命令；⚠ 子进程环境走**白名单三键**
│       │                         （`PATH` / `JAVA_HOME` / `LANG`）：Node 侧那份
│       │                         `{...process.env, ...CLEARED_KEYS}` 要**显式清空**的 8 个模型 Key
│       │                         在 Java 这边**天然缺席** ⇒ 「计算过程不调模型」是**结构性保证**
│       │                         而不是约定（`CLEARED_KEYS` 因此是个**文档性常量**）；
│       │                         ⚠ stdout 现在是 IPC 通道必须**读干**，解析不成 JSON 的脏行
│       │                         **转进 stderr 缓冲**而不是丢掉；⚠ 父进程侧的
│       │                         `addShutdownHook → SIGTERM → 5s → SIGKILL` **刻意不在本类装**
│       │                         （在这里装就得挂一份静态活表，既泄漏 hook 又与登记处打架），
│       │                         收口在 `VectorQaJobRegistry.cancelAllInFlight()`；
│       │                         ✅ **批次 V8b 已装上**：hook 由 `VectorQaMaintenance` 装/摘，
│       │                         宿主 `systemctl stop` 不再留孤儿子进程、盘上也不再停在
│       │                         `status:"running"`，宿主机验收步骤见 `V9-host-runbook.md` §5）
│       │                       + InProcessVectorQaWorker（同接口的**109 行**进程内实现，批次 V6，
│       │                         **V7 扩到 131 行**补同一个 `Run` 面、**V8 修 `alive()` 竞态后 139 行**；⚠ `terminate()` 与 `destroy()`
│       │                         在它是**同一个动作**——线程杀不掉，只能 `interrupt()`：
│       │                         直接调 `VectorQaWorkerMain`，给测试与「宿主不想 fork」的形态用；
│       │                         ⚠ **尚未装配**成 Bean，装配走 `vectorQaWorkerLauncher`）
│       └── web/                控制器 + 响应壳 + 异常翻译 + 请求体限制 + 501 出口
│                               （批次 3E-2：AuditStreamController 是**第三个控制器**，
│                                 返回 void 直写 getOutputStream()，自己读体自己限 64MB，
│                                 整条路径放行 BodyLimitFilter）
│                               + 请求日志三件套（上游同步轮）：RequestLogFilter（@Order 最高，
│                                 签发/透传 X-Request-Id + 慢请求 + 4xx/5xx 分流）、
│                                 RequestContexts（服务层取当前 requestId / 已耗时，
│                                 走 RequestContextHolder 而不是穿透形参）、
│                                 OrgGraphRequestLogs（org-graph 前缀专属的失败行，
│                                 对拍走的就是这段渲染代码）
│                               + 向量质检的路由面（批次 V7 起，**八个类 / 1128 行** = V7 的六个 **830**
│                                 + V8d 新增 `VectorQaOptionsFilter` **108** + V8e 新增 `ContentTypeWriter` **155**，
│                                 并把 `VectorQaController` 从 **104** 扩到 **139**）：
│                                 VectorQaRouter（**393 行**，`PREFIX` / `MAX_BODY_BYTES` 两个常量
│                                 + **19 条 `Route` 映射表** + `matchRoute`（method 相同**且**段数相等，
│                                 `:param` 段吃任意值）+ WHATWG 口径的**最小 URL 解析**
│                                 （`parseUrl` / `removeDotSegments` / `validHost` / `isHex`）
│                                 + `OPTIONS` 短路（**在匹配路由之前**就 204 + 三条 CORS 头）
│                                 + 成功外壳 `envelope` 与错误外壳 `sendError` + **`RAW` 哨兵**。
│                                 ⚠ `Content-Type` 的字面量是 `application/json;charset=utf-8`
│                                 （分号后**无空格**），与导出 CSV 那条 `text/csv; charset=utf-8`
│                                 （**有空格**）**不同**，两个都在 golden 里逐字比）
│                                 + VectorQaController（**139 行**，Servlet 皮：`read` / `write` /
│                                 `dispatch` 三面。⚠ L 段 182 例驱动的是**直接构造的**
│                                 `VectorQaHttpRequest`，生产路径上多出来的这一层皮由
│                                 `VectorQaControllerTest` 单独钉。⚠ **V8c** 把方法级 `@RequestMapping`
│                                 从绝对前缀改成相对路径 `{"", "/**"}`（两级注解是**拼接**不是覆盖）、
│                                 **V8d** 抽出 `urlOf` 与 filter 共用同一份 URL 拼法、**V8e** 把 `write`
│                                 里的 `Content-Type` 改走 `ContentTypeWriter`）
│                                 + VectorQaOptionsFilter（**108 行**，批次 V8d：`OPTIONS` 在进
│                                 `DispatcherServlet` **之前**由它答 ⇒ **204 + 正好三条 CORS 头**；
│                                 `shouldNotFilter` 只放行 `/api/vector-qa` 前缀下的 `OPTIONS`、
│                                 命中就委托同一个 `VectorQaRouter`，其余一律交回 `chain`。
│                                 ⚠ 装配成 `GraphBuilderServerConfiguration` 的第 **27** 个 `@Bean`）
│                                 + ContentTypeWriter（**155 行**，批次 V8e：绕开容器对 `setContentType`
│                                 的**空格规范化**，把 `text/csv; charset=utf-8` 这个字面量**逐字**写到 wire 上）
│                                 + VectorQaQuery（**120 行**，`URLSearchParams` 口径的查询串解析：
│                                 百分号解码与 `+` 转空格、同名多值取第一个、缺键给 `null` 而不是空串）
│                                 + VectorQaHttpResponse（**88 行**，`writeHead` / `end` / `headersSent`
│                                 的**捕获式**实现，头的插入序用 `LinkedHashMap` 保住）
│                                 + VectorQaRouteContext（**87 行**，`body()` **只解析一次**：
│                                 20MB 上限 → 413 `REQUEST_TOO_LARGE`、空体兜成 `{}`、
│                                 解析失败 → 400 `REQUEST_JSON_INVALID`。⚠ 上限住在这里而**不是**
│                                 Filter：Node 的 `parseBody` 是「**先累积再判长度**」，
│                                 挪进 `BodyLimitFilter` 会变成「读之前就拒」⇒ 与 golden 分叉
│                                 ⇒ **原计划的 `VectorQaBodyLimitFilter` 没做、也不该做**）
│                                 + VectorQaHttpRequest（**38 行**，`{method, url, host, body}` 四面的
│                                 不可变记录。⚠ **存在的唯一理由是对拍**：182 例要能在**不启动
│                                 Servlet 容器**的前提下回放，`url` 存的是**未解码原文**）
├── package.json                npm 脚本入口：install:web / build:web / dev:web / preview:web
├── config/                     外置配置：config.yml.example 入库，config.yml 各环境自备（已 gitignore）
├── web/                        前端（Vite + React，自 Node 版 graph-builder 迁入；产物 web/dist）
│                               ⚠ src/ 与 Node 仓 HEAD **逐字一致**（上游同步轮 diff -rq 实测），
│                               含 utils/logger.ts：浏览器侧同一套日志口径 + X-Request-Id 串联
├── data/                       数据根目录默认值（模板库入库；graphs/ 等运行时产物已 gitignore）
├── scripts/                    dev-up.sh：一键拉起本地环境（只需 JDK 17）；milvus-standalone.sh：本地拉起 Milvus **2.6.0** standalone（up / status / logs / down / probe）；milvus-lexicon-probe.py：词表 collection 的真库探针（A1 / A2 / A15 / A16，python3 标准库零依赖）；A13LexiconDryRun.java：A13 干跑（真实源表走真实 Java 路径验长度上限，⚠ 不参与构建）
└── docs/                       8 份文档，见下
```

规模（只计 `.java`，⚠ 本节数字**按当前树重算**——原文的 215 / 218 / 32 在 HEAD 上就已与树不符）：
主代码 **214** 个文件 / **79934** 行（core 133 / 59818 + server 81 / 20116），
测试 **212** 个文件 / **72826** 行（core 145 / 48837 + server 67 / 23989，测试/主代码 **0.91×**），
对拍语料（**已冻结**，随仓提交）**30** 份 golden：core `src/test/resources/parity/` **18** 份
（✅ 含本批新增的 `milvus-lexicon-golden.json`）+ server **12** 份。生成器 `parity/`（31 个脚本 / 23590 行）**已从本仓删除**，但三轮上游同步都证明
「不能再重刷」是不成立的：脚本目前躺在仓外两处副本（`/lqh/code/java/graph-builder-java/parity/`
与其工作拷贝 `/tmp/gbpar/parity/`，两份已不同步、`/tmp` 还不持久），第二轮还升级过假驱动 5 处
（`docs/03-parity-testing.md` §7.27 #230）；第三轮重跑后 **0 diff**，反过来暴露了「golden 没变
≠ 行为没变」这个更隐蔽的问题（§7.28 #236）。⚠ 该把副本正式收在哪里是个**未决项**，见 §7.27 末尾。
文档（README + `docs/` 8 份）**26596** 行（含 `docs/07` 那份 **1489 行**的关键词词表方案，✅ **v3.6 已落地**）。

拆两个模块的目的：宿主若只想复用「模板校验 + 质量评分」（例如在自己的发布流程里插一道门禁），
依赖 `graph-builder-core` 即可，不必吞下 Spring Boot 与文件存储。

## 文档

| 文档 | 内容 | 什么时候看 |
| --- | --- | --- |
| [`docs/00-migration-plan.md`](docs/00-migration-plan.md) | 转换方案总纲：现状盘点、技术选型、JS→Java 映射规则、Phase 1-3 范围、数据兼容、灰度分组、风险表 | 评审方案、决定切换节奏 |
| [`docs/01-module-mapping.md`](docs/01-module-mapping.md) | JS 源文件 → Java 类的逐文件映射、移植状态、已知差异 | 找「某个 JS 函数去哪了」 |
| [`docs/02-api-contract.md`](docs/02-api-contract.md) | **68** 个端点的覆盖情况（`/api/org-graph/*` 的 **49** 个 + `/api/vector-qa/**` 的 **19** 个，**68 个全部实现**，无条件 501 与条件性 501 均已归零；**批次 3E-1 之后全工程无条件 501 归零**，含 `/api/graph-builder/tools/node-review`；**台账 #297 起对话建图与 `builder-agent/**` 透传整体移除**，SSE 审核迁到 `POST /api/org-graph/audit-stream`）、响应壳（含 SSE 帧流这第五种形状）、错误码、nginx 分流建议 | 配网关、联调前端 |
| [`docs/03-parity-testing.md`](docs/03-parity-testing.md) | 三层验证、Node↔Java 测试映射、golden 与 TSV 语料的复算方式、语义差异专项、对拍缺陷台账（#1–**#297**，最新四轮是 §7.25 上游同步、§7.26 运行期实测、§7.27 上游同步 2 与 §7.28 上游同步 3；Phase 4 的各段见 §3.30 起） | 验收、排查「结果和 Node 版不一样」 |
| [`docs/04-integration-guide.md`](docs/04-integration-guide.md) | 三种集成形态、Bean 覆盖点、配置对照表、与宿主的冲突点、冒烟清单 | 真正往平台里并的时候 |
| [`docs/05-vector-qa-migration-plan.md`](docs/05-vector-qa-migration-plan.md) | **vector-qa 移植方案（Phase 4，V0–V8h 已交付、只剩 V9 的「nginx 灰度切换 + 前端真机联调」两步）**：契约冻结清单、Java 落点、三个架构决策（fork JVM / WorkbookReader SPI / 进程内队列）、20 条数值与字节级红线（⚠ **V6 关闭第 12 条 ⇒ 全部落地**）、十四段对拍语料（⚠ 生成器实测已排到**二十二个顶层段** + **三份产物**）、§7.4 的 **C8 对照表**（Node 侧 54 个既有测试 → golden 段/例名）、工作量评估（⚠ 原估 **≈41.5 人日**那套推算基数**已作废**，改以**逐批实测相加 ≈32.5 人日**为准，含 **V8b** 那 1 人日、**V8c** 那 0.5 人日、**V8d** 那 1 人日、**V8e** 那 1 人日、**V8f** 那 0.5 人日、**V8g** 那 0.5 人日与 **V8h** 那 0.5 人日）与 V0–V9 批次计划（**2479 行**） | 决定要不要把向量质检域也接过来的时候 |
| [`docs/06-software-design.md`](docs/06-software-design.md) | **软件设计文档（SDD）**：整体方案与分层架构、11 条架构决策、领域模型、68 个端点的接口设计、8 条业务处理流程（建图 / 发布 / 质量流水线 / AI 审核 / 部署 / 向量质检 / 启动自检）、数据存储设计、core 与 server 逐包模块介绍、横切设计（配置 / 日志 / 异常 / 并发 / 性能 / 安全 / 扩展点 / JS 语义兼容层）、测试设计、部署运维、已知限制与演进方向 | 想**整体理解这套系统**、评审设计、改动前确认边界时（不依赖「Node 版原实现」这个前提也能读懂） |
| [`docs/07-milvus-keyword-recall.md`](docs/07-milvus-keyword-recall.md) | **Milvus 关键词词表 Collection 设计与实现方案**（✅ **v3.6：已落地** —— **U-1 ~ U-20 全部关闭、批次 0 ~ 5 全部完成**；**47 个新单测** + **8 个真 Milvus 2.6.0 联调测试**全绿、A16 探针 **34 PASS / 0 FAIL / 9 INFO**、既有 golden **0 diff**；⚠ **检索侧改造仍未排期** ⇒ 本期是「**先建后用**」）：在既有 HugeGraph + Milvus 之上**新建一个独立 collection**（默认 `graph_scene_text_lexicon`）承载关键词词表，让检索软件**只从 Milvus 全量拉词表**即可完成关键词（词法）召回。核心决策：**Milvus 只做「词表分发」、不做任何匹配** —— 检索侧判档算子是 `mn.contains(kw)`（**query ⊇ 关键词**），与 Milvus 全部标量算子（`array_contains*` / `LIKE` / `INVERTED`）**方向相反**，且 **2.6.0 不支持嵌套数组**、**无 NGRAM**（需 2.6.2+）、**无字符级 n-gram analyzer** ⇒ 判档 / IDF / 排序必然留在应用侧。含 **13 个标量 + 1 个占位向量 = 14 个字段**的字段表（⚠ Milvus **没有「纯标量 collection」**，官方 schema 要求「至少一个向量字段」⇒ 必须带一个**恒为常量 `[0,0,0,0]`** 的 `placeholder_vector`，`FLAT` + `L2`，**禁止用于 ANN**；🔴 2.6.0 **拒绝 `dim=1`**、实测下限 2 ⇒ 定 `dim=4`）、建表 REST 载荷、逐字段来源映射、**增量同步方案**（`sceneMeta` 每轮从整份文档全量重建 ⇒ **全量 `upsert` + `pruneStale` + `count` 自校验**即收敛，**不需要** embedding 回填 / 标量对账 / 改 hash）、消费契约（⚠ Array 字段读回是**嵌套 proto-JSON**，必须 unwrap）、配置、模块改动清单、17 条单测 + 17 项真库验收（A1 ~ A17）、13 条风险与批次计划。⚠ **硬约束**：写进 Milvus 的内容**全部来自建图进程内存**（`document` + `TreeRows.buildSceneRows` / `buildTreeRows` 的产物），接线点在与图后端无关的 `GraphDeployer.syncLexicon`（**neo4j 后端也照写**），且**不改** `HugeGraphBackend` / `MilvusStore` / `VectorStore` SPI / `DeployStepPlan`。✅ **已落地的关键决定**：占位向量 `dim=4`、`rp_*` 缺席**恒写 `[]`**（不设 nullable，A2 实测通过）、字段名用 `desc`（实测无保留字冲突）、词表同步失败 ⇒ 该 target **`failed`**、collection 名**派生** `<collection>_lexicon`、词表同步**独立恒同步**、`MilvusClient.java:29` 注释 3.0.3 → **2.6.0**；⚠ **任何字段超长 / 数组超容量一律报错，不截断不丢弃**（新增 `MILVUS_LEXICON_VALUE_TOO_LONG` / `_ARRAY_TOO_LARGE` / `_MISMATCH` 三个错误码，已登记进 `docs/02` §5；🔴 `max_length` 的单位是 **UTF-8 字节**，校验在 **build 阶段**完成 ⇒ 失败时库里**不留半成品**，代价是**一条脏数据会打红整个部署**）；`rp_*` **不去重不排序不合并**（保「与 HugeGraph 逐字相同」）、资产删除**不清理**词表行、schema 含 `menu`(1024)、✅ **`sd_intent_type` 已按 U-20 撤销**（与 `scene_type` 逐字同值）。✅ **A13 已双通道实测**（脚本复算 + `scripts/A13LexiconDryRun.java` 走**真实 Java 路径**）：真实生产源表 2142 数据行 / 意图行 **1827** ⇒ **词表行数上界 1827 ≪ 单窗口 16384 ⇒ 一页取完**；**全部字段零超限**（最小余量 `title` 69/512 ≈ 7×、`rp_aliases` 元素 183/512 ≈ 2.8×）。⚠ 顺带查出检索侧一个**今天就存在**的缺陷：`lex_hg` 读 `SceneText` 顶点、靠 `text_kind` 反推词表，而本仓只产 2 类素材 ⇒ **关键词 / 词组 / 负例全为空，词法路已退化**，改读词表 collection 即可修掉（§9.5）。⚠ 另报告两处数据事实：**`rp_negative_examples` 源表整列为空**（「负例一票否决」当前不生效，源表一填即生效、零代码改动）、**`scene_index` 当前恒为 0**（1 功能 1 隐式场景） | 要让 Milvus 支持关键词召回、评审 collection 设计与增量方案、接手检索侧改造时 |

## 当前覆盖范围

**Phase 1（已交付）**

- 资产注册表、模板库、私有模板迁移、manifest 版本链校准（启动自检）
- 草稿读写、历史归档与恢复、骤减防线
- 两关校验：`TemplateDrivenGraphValidator`（骨架）+ `X6GraphTemplateValidator`（字段/枚举/条件必填）
- 发布门禁 `release-gate`、发布 `publish`、发布申请与审批（提交 / 列表 / 批准 / 驳回）
- 质量流水线全量：规则注册表（6 条规则）、扫描引擎、五维评分、豁免存储（规则级 + finding 级，带过期与审计）
- 源模型规范化与摘要、部署差异计算、顶点/边 ID 规则
- HTTP 层：响应壳、异常翻译、健康检查、按路径的请求体限制、501 出口

**Phase 1.5（已交付）**

- 资产维护：`PATCH/DELETE /assets/{id}`、`PUT /assets/{id}/active`（版本回滚）、
  `DELETE /assets/{id}/draft`（放弃草稿 + 作废质量产物）、`DELETE /assets/{id}/versions/{v}`
- 内容浏览：`GET /assets/{id}/content`（检索 + 类型分布 + 服务端分页）、
  `/entities/{nodeId}`（全量属性 + 关联边 + 邻居）、`/diff`（两版本增删改）
- 顺带补齐的两处 Phase 1 缺口：`clearQualityArtifacts`（Node 在回滚为草稿时也会调）、
  `/assets/{id}/**` 全线改用严格解析（不再 trim、不再回落默认资产）

**Phase 2 批次 2A（已交付）**

- LLM 语义质检 `QualitySemantic`（← `tools/quality-semantic.js`）：R01–R04 四条规则的判定项采集、
  `digestOf`、prompt 拼装（`PROMPT_VERSION="v4"`）、宽松 JSON 解析、`index` 强制转换、
  `qf-` 指纹、按规则并发，`quality/llm-cache/<ruleId>-<digest>.json` 读写与每规则 100 份裁剪
- 扫描缓存 `QualityScanCache`（← `tools/quality-cache.js`）：进程内 LRU + TTL（50 条 / 10 分钟），
  门禁与 `/quality/scan` 共用；缓存键比 Node 多一维 `skipDigestCheck`（刻意修复，见
  `docs/03-parity-testing.md` §7 #49）
- 扫描结果落盘 `AssetStore.saveScanReport`：`quality/scans/latest.json` 原子写 + 目录只留最新一份
- `/quality/scan` 补齐 `semantic`（`{llmAvailable, promptVersion, rules[]}`）与真实 `cacheHit`
- `POST /review-state`：审核工作台的两关校验 + 待审汇总（501 出口 21 → 20）

**Phase 2 批次 2B-1（已交付）**

- 增强提议 `EnhanceProposals`（← `tools/enhance-proposals.js`，989 行）：七类任务 E01–E07 的
  注册表与双向校验、按 `code` + `values.mode` 分派、`propose()` 编排、E01/E06 的 LLM 批次生成
  （每批 10 个目标，失败降级为 `deferred`）、`pp-` + sha1 指纹的稳定提议 ID
- 边属性白名单 `EdgeProperties`（← `tools/edge-properties.js`）：`buildFieldIndex` /
  `acceptsProperties` / `sanitizeEdgeProperties`，枚举比较严格相等（`1` ≠ `"1"`）
- 审核会话存储 `ReviewStore`（← `tools/review-store.js`，349 行）：会话 schema、`computeStats`、
  `createReview` + `keep` 淘汰、`list/latest/prune`、`decideReview` 的四类 `ignored` 原因与
  判定顺序、`recordApplyResults`（为 2B-2 预留，本轮已被单测覆盖）
- N07 异步任务表 `EnhanceTaskRegistry`（← `routes/org-graph.js:2045-2091`）：TTL 30 分钟、
  进度回调兼作心跳、`poll()` 返回响应体深拷贝；资产删除时一并清空
- 落盘 `AssetStore.saveProposalReport`（`quality/proposals/<id>.json`，只留最新一份，
  **不带** `savedAt`）与 `reviewsDir`
- 5 个端点：`POST /enhance/proposals`（含 `async`）、`GET /enhance/proposals/task`、
  `GET /reviews`、`GET /review-session`、`POST /reviews/decide`（501 出口 20 → **15**）

**Phase 2 批次 2B-2（已交付）**

一个端点，但把两个原属 Phase 3 的模块提前拉了进来——任何被采纳的行级补丁都会触发一次重投影，
绕不过去（依赖链见 `docs/00-migration-plan.md` 批次 2B）：

- 源表双向映射 `SourceModel.toRows` / `fromGraphDocument`（← `tools/source-model.js:501-760`）：
  规范值 → 表头文本行（投影器的输入），以及 GraphDocument → 源模型（历史资产回填）
- ID 树映射 `IdTreeMapper`（← `tools/id-tree-mapper.js:298-724`，427 行）：
  `buildDocumentFromIdTree` + `detectIdTreeColumns` / `detectPathTreeColumns` / `inferSceneType`
  + 19 张表头别名表；同文件的 `parseTabularSections` 与 `buildDocumentFromPathTree` 留给批次 2D
- 确定性投影 `GraphProjector.project()`：derived 三件套（sceneType / relationMeta /
  capabilityMeta）、布局与 `review_status` 继承、metadata 合并、`stampProvenance`
- 审核应用 `ReviewApply`（← `tools/review-apply.js`，538 行）：源表补丁（数组字段的
  add / remove / replace / manual + 标量字段写）、语义边补丁（E03 / E04）、重投影、
  `STALE_TARGET` 前置值校验与 `touched` 链、复检归因（`verified` / `remaining` ≤ 5 条）、
  `metadata.review_log` 审计（保留 200 条）、15 种 `reason`
- `QualityPipelineService.resolveContext` 的 `derived` 分支 + 4 参 `allowDerived` 重载
  （发布门禁传 `false`）：顺带消掉 Phase 1 遗留的「`modelDerived` 恒 false」缺口
- `ReviewStore` 的 5 处入参守卫改抛 `IllegalStateException`，让 HTTP 面落回 Node 的
  `500 + ORG_GRAPH_ERROR`（见 `docs/03-parity-testing.md` §7 #60）
- 1 个端点：`POST /reviews/apply`（501 出口 15 → **14**）。⚠ 它会 `saveDraft(force:true)`
  覆盖草稿与草稿源表并归档旧稿，属**写路径**，灰度分组从 B2 改判为新的 B3 组（随 A 组同切）

**Phase 2 批次 2D-1（已交付）**

原计划 2D 一并引入 Apache POI 与 PDFBox，实际按「能不能拿到构件」重切成两批
（理由见 `docs/00-migration-plan.md` 批次 2D）：

- 严格 CSV 解析 `CsvParser`（← `tools/knowledge-builder-data-import.js` 的 `parseCsv`）：
  逐字符状态机，引号纪律 / BOM / 裸 CR / 表头唯一性与列数校验，错误码 `DATA_PARSE_INVALID`
  （Node 侧就是**无前缀**的裸码）
- JS 数字口径 `JsNumbers.toFixedNumber`：`Number(x.toFixed(n))` 的等价实现，必须用
  `new BigDecimal(double)`（二进制精确值）而不是 `BigDecimal.valueOf`（最短十进制），
  否则 `(0.145).toFixed(2)` 在 V8 是 `0.14`、在 Java 会得到 `0.15`
- 表格区段 `IdTreeMapper.parseTabularSections`：多表文本 → 表格区段（含末行截断重试）。
  **顺带修掉上一轮把它写成恒返回 `[]` 的缺陷**（`String.join("\\n")` 字面反斜杠，
  见 `docs/03-parity-testing.md` §7 #64）
- 源表导出规划 `SourceExcel`（← `tools/source-excel.js`，198 行）：Node 的四个导出全部移植，
  `exportSourceModel` 只交出 `ExportPlan{fileName, sheetName, headers, extraColumns, aoa,
  rowCount, warnings}` —— **规划与产字节分离**，于是 `core` 不感知 POI
- 文档解析 `DocumentParse`：`path.extname` 口径的扩展名识别（43 例语料 0 diff）、
  文本清洗、工作表整形（2000 行 / 500 字符两级截断）、响应体 8 键拼装与 19 万字符截断
  （`xlsx` / `xls` **永不截断**：ID 直连建树要全量行）
- 文档分诊 `DocumentTriage`（← `routes/org-graph.js` 内联的 5 个函数）：确定性画像、
  表头-模板字段匹配（`label`/`key` 全等 + 双向部分匹配）、裁决矩阵
  （`idTree` > `suggest_tabular` > `extract` > `reject`）、相关性 prompt 与回包归一（`maxTokens=300`）
- `server/spi/`：`DocumentTextExtractor`（**本批只立边界、不给默认实现**，2D-2 已补齐，见下）、`XlsxWriter`、
  `DocumentTextExtractors`（`ObjectProvider` 收口，让「零适配器」是正常状态而非装配错误）
- `server/adapter/SimpleXlsxWriter`：**零依赖**的 xlsx 写出（`ZipOutputStream` + 手写 5 个
  OOXML 部件，约 190 行），于是导出端点在宿主什么都没装时也是可用的 200
- `AssetStore.resolveSourceModelScope`（导出模型来源三选一）+ `web/UriEncoding`
  （等价 `encodeURIComponent`，**不能用 `URLEncoder`**：空格 / `~` / `*` 三处口径不同；
  批次 2C-2b-1 已把它下移成 `core/text/UriEncoding`）
- 3 个端点：`POST /document-triage`（**完整**）、`POST /source-model/export`（**完整**，
  响应头与读回 AOA 都对齐 golden）、`POST /parse-document`（文本通道 + 全部错误出口，
  二进制通道走 SPI）。无条件 501 出口 14 → **11**

**Phase 2 批次 2D-2（已交付）**

`/parse-document` 的 docx / pdf / xlsx / xls **二进制通道**补全，**条件性 501 归零**，
三个文档端点全部完整交付：

- `server/adapter/PoiXlsxTextExtractor`（~~499 行~~ → **116 行**，批次 V2b 把单元建模提出成
  `SheetJsCell` / `SheetJsRange` / `SheetJsGrid` 三个包级类之后，这里只剩渲染面的编排；
  **docparse golden md5 逐字节未变**）：xlsx / xls。POI **只当容器解析器**用，
  取值与渲染一律走 SheetJS 口径——`sheets[].data` 是 `sheet_to_json(header:1)` 的原始值，
  `text` 里的 CSV 是 `cell.w` 的渲染值。复刻 `!ref` 的四条采纳检查与 refguess 包围盒、
  空白格「不存在」语义、错误格字面量、「公式无缓存值整格丢弃」
- `server/adapter/PoiDocxTextExtractor`（313 行）：docx。不用 `XWPFDocument`，
  而是直接 DOM 遍历 `word/document.xml` 复刻 `mammoth.extractRawText` 的三行规则、
  `w:pict` 的 `toExtra()` 冒泡、以及「段落标记被删除」时的累积语义
- `server/adapter/PdfBoxTextExtractor`（73 行）：pdf。`Loader.loadPDF` + `PDFTextStripper`，
  分隔符全部**显式钉死**（默认取 `System.lineSeparator()`，跨平台会漂）
- `core/text/SheetJsFormat`（**2275 行**）：SheetJS SSF 引擎的逐行移植，四张内建表由
  `parity/tables.js` **机械抽取**而非手抄。**不用 POI 的 `DataFormatter`**——实测 1558 组语料上
  有 40.37% 的格子与 SheetJS 不一致、完全干净的格式数为 0；移植后 9295 行语料 **0 diff**
- `core/text/JsNumbers`（328 行）：从「一个 `toFixedNumber`」扩成完整 JS 数字口径
  （`toString` / `toFixed` / `toPrecision` / `toExponential` / `round` / `floor` / `toInt32`），
  3264 行 V8 实跑语料 0 diff
- `server/config/PoiDocumentExtractorConfiguration` + `PdfBoxDocumentExtractorConfiguration`：
  `@ConditionalOnClass` 退避 + `@ConditionalOnMissingBean(name=…)` 覆盖点。POI / PDFBox 是
  `<optional>true</optional>` 的编译依赖（fat jar 自带、宿主以 starter 集成时不继承），
  缺席时对应配置整体跳过、服务照常启动
- 对拍设施：14 个**二进制夹具**（`server/src/test/resources/fixtures/sample*.{xlsx,xls,docx,pdf}`，
  约 560KB，由 `parity/build-binary-fixtures.js` 确定性生成，**Node 与 Java 读同一份字节**）
  + `parity/dump-docparse.js` 的 **G 段 14 个场景**（`docparse-routes-golden.json`
  51 场景 / 510KB → **65 场景 / 710KB**）+ 三份 TSV 语料脚本（`nums.js` / `tables.js` / `ssf.js`，
  共 12641 行，重算方式见 `docs/03-parity-testing.md` §3.9）
- ⚠ **pdf 通道与 Node 刻意不一致**：Node 侧 `pdf-parse` 已升到 2.x（导出对象而非函数）而
  `routes/org-graph.js:670-671` 仍按 1.x 调用，任何 pdf 都恒 500。Java 侧按设计意图返回 200，
  golden 照实记录 Node 的 500，测试**同时**断言两者（`docs/03-parity-testing.md` §7 #69）。
  Node 侧修法：`new (require('pdf-parse').PDFParse)({data: buf})`
- 端点计数不变（`/parse-document` 在 2D-1 就已算实现），但**501 出口从「11 无条件 + 1 条件性」
  变成「11 无条件」**

**Phase 2 批次 2C-1（已交付）**

图后端与部署的**只读半边**：不需要网络、不需要外部构件、结果完全由输入决定的那部分。
四条选型决策已定（双后端全移植 / `java.net.http.HttpClient` 直连 REST 不引 driver /
SSH 隧道用 Apache MINA SSHD 做成 SPI / `graph-deployer` 完整移植不留 Node 分流），
详见 `docs/00-migration-plan.md` §3：

- `core/backend/TreeRows`（← `graph-backend/rows.js`，243 行）：`buildTreeRows`（Cypher 语句 +
  参数 + `cypherIdByDocId`）、`buildVectorRows` / `buildVectorRowsWithAnchors`、`buildSceneRows`、
  `SCENE_META_SECTIONS` 与 `normalizeSceneMetaValue`
- `core/backend/DeployClosure`（← `closure.js`，275 行）：`buildExpectedClosure` +
  `evaluateClosure`，部署后的计数型闭合校验
- `core/backend/GraphServerBaseline`（← `graph-server-baseline.js`，262 行）：把库里**实际**的
  数据还原成「文档 + 素材」当增量基线（按版本文件比对答不了「库里现在是什么」）
- `core/source/SceneMaterials`（← `scene-text-exporter.js` 的 `collectSceneMaterials`）：
  两类素材（标题+描述合并 / 别名；召回词组不向量化）与 `stats` 三计数
- `server/service/DeployTargets`（← `graph-deployer.js` 的目标层四件套）+
  `DeployProgressRegistry`（← 路由里的模块级 `deployProgress` Map）+ `DeployService`
- 端点：`GET /deploy-targets`、`GET /deploy-progress`（**完整交付**）。无条件 501 出口 11 → **9**
- 配置面：`GraphBuilderProperties.Deploy` 补齐三套 `SshTunnel` 子树与 `api-style` / `metric` /
  `token` / `prune-batch` / `scene-vector-graph-id`；`upsert-batch` 默认值从骨架期的 100
  **修正为 500**（对齐 Node 的 `Number(x) || 500`）
- 对拍设施：`parity/dump-deploy.js`（857 行，七段 A–G）→ `deploy-golden.json`（110KB，
  A–F 六段共 108 段）+ `deploy-routes-golden.json`（23KB，17 组目标解析 + 14 个路由场景）。
  已实测**重跑与提交版逐字节相同**
- **零新增依赖**：只读内核是纯函数，目标解析只读 Spring 配置，本轮没有任何新构件进本地仓库

**Phase 2 批次 2C-2a（已交付）**

`POST /deploy-graph` 的**下层依赖**：向量库（Milvus REST）+ 语义向量化（embedding）。
本批**不新增任何端点**，两个部署写端点仍是 501：

- `core/vector/*`（← `tools/vector-store/*`，~900 行）：`VectorStores`（provider 注册表 +
  两级校验 + `providerOf`/`resolveVectorStore`/`listVectorStores`）、`MilvusClient`（867 行，
  collection/index 装配、`loadState` 轮询、重试与退避、`normalizeCount`/`normalizeHits`/`normalizeIds`）、
  `MilvusStore`（743 行，`ensure`/`upsert`/`count`/`pruneStale`/`listPks`/`sample`/`search` 全契约面，
  含 408 批大小减半与 `{downshift:n}` 进度透传）、`Neo4jNativeVectorStore`（`external()==false` 的原生通道）
- `core/embedding/*`（← `tools/embedding-service.js`，327 行）：`EmbeddingRoutes`（环境变量 →
  qwen / siliconflow / maas 路由解析、`splitEmbeddingEndpoint`、`endpointUrl`）、`EmbeddingService`
  （769 行，sha256 磁盘缓存 + 攒批 2s 定时 flush、批处理、并发上限 2、进度事件、`flushDiskCache`）、
  `HttpEmbeddingClient`（刻意放 core，只依赖 `HttpTransport`）
- `core/http/*`：`HttpTransport` 出站传输 SPI（`Request` 可变流式 + `Result(status, body)`）、
  `HttpTransportException`（带 `abort()` 位，复刻 Node 的 `AbortError` 判据）、
  `RemoteServiceException`（`errorName`/`code`/`status`/`path`/`body`，Milvus 与 HugeGraph 共用）
- `core/backend/{VectorStore,VectorProgress}`：从 Phase 1 的占位骨架**重塑成 Node 契约**，
  参数一律 `ObjectNode`（各 provider 认的键不同，用 record 就无法与 Node 共享同一份 golden）
- `server/adapter/JdkHttpTransport` + `HttpTransport` Bean（`@ConditionalOnMissingBean`）：
  `java.net.http.HttpClient` 直连 REST，**零新增依赖**
- 对拍设施：`parity/dump-vectorstore.js`（1407 行，九段 A–I）→ `vectorstore-golden.json`
  （379KB / **328 用例**，md5 `bb14a8ab54fd8dda9dbfad55698bcbc2`，已实测重跑逐字节相同）。
  Java 侧新增 5 个 core 测试类（`MilvusClientTest` / `MilvusStoreTest` / `VectorStoresTest` /
  `EmbeddingRoutesTest` / `EmbeddingServiceTest`）+ 2 个夹具（`VectorStoreGolden` / `EmbeddingGolden`），
  以及 `JdkHttpTransportTest`。测试数 623 → **694**（core 412→471 / server 211→223）
- **覆盖守卫**（本批新增）：夹具的 `markCovered` + `@AfterAll` 的 `assertSectionCovered`，
  golden 里只要有用例没被任何测试方法消费就红——堵住「表齐但只跑了一半」的静默漏测
- 修掉 **2 个真实移植 bug + 1 个夹具并发 bug**（台账 #97–#100）：`normalizeCount` 漏了
  「JS 数组也是 object」分支 → `count()` 恒 0，会让每次部署都误报「向量缺失」；
  `normalizeHits` 把 falsy hit 的 score 落成 `null`，而 Node 的 `Number(null)===0` → 必须是 `0`；
  `FakeTransport` 非线程安全 → `embedTexts:threeGroups` 约 1/3 概率随机红
- **沙箱不允许 socket**（`bind`/`connect` 都是 `Operation not permitted`）：`JdkHttpTransport`
  的三处口径拆成不开 socket 的包可见静态助手直接单测，这条纪律同样适用于 2C-2c 的隧道

**Phase 2 批次 2C-2b-1（已交付）**

`POST /deploy-graph` 的 **HugeGraph 协议层**：REST/Gremlin 客户端 + schema 演进。
本批**不新增任何端点**，两个部署写端点仍是 501：

- `core/backend/HugeGraphClient`（1137 行 ← `hugegraph-client.js` 601 行）：`request` 的重试/退避
  与错误码矩阵（`HG_HTTP_*` / `HG_TIMEOUT` / `HG_NETWORK_ERROR` / `HG_RETRYABLE` …）、`gremlin`
  的**两条** `HG_GREMLIN_ERROR` 出口（含「HTTP 2xx 但 body 带 `exception`」这条）、schema CRUD 的
  `taskId` 提取（`createSchema` **只对 `indexlabels` 提**，`deleteSchema` 对除 `propertykeys`
  外的三类都提）、`getTask` / `waitTask` / `waitAnyTask`、
  计数与取值族、批量分片（上限 500）、`dropVertices`（`HG_DROP_STALLED` / `HG_DROP_INCOMPLETE`）、
  `dropVerticesByIds`（`hasId` 与 `biz_id`/`func_id` 双口径）
- `core/backend/HugeGraphSchema`（811 行 ← `hugegraph-schema.js` 414 行）：33 propertyKey /
  3 vertexLabel / 5 edgeLabel / 9 indexLabel 四组常量、`planSchema` 三桶（`create` / `reuse` / `append`）、
  `validateExisting` 与 `appendable{Vertex,Edge}Label`、`ensureSchema` / `inspectGraph` / `resetGraph`。
  演进策略是**只增不减**：只缺属性就走 `action=append`，不重建已有 label
- `core/backend/{GraphBackend,DeployRequest}`：从 Phase 1 骨架**重塑成 Node 契约**
  （`id()` / `capabilities()` / `deployDocument()`，summary 一律 `ObjectNode`——两个后端的键集不同，
  用 record 就没法与 Node 共享同一份 golden）；骨架期凭空设计的 `DeployResult` **已删除**，
  新增 `DeployProgress` / `BatchProgress` 两个进度形状
- `core/http/RemoteServiceException` 新增 `details()` + `withDetail()`：承接 Node 往 error 对象上
  挂的 `batchIndex` / `batchFrom` / `batchSize` 与 `SCHEMA_MISMATCH` 的 `detail`
- `core/text/UriEncoding` 从 `server/web` **下移到 core**（HugeGraph 拼 REST 路径要用，
  而 core 不能反向依赖 server）；口径不变
- 对拍设施：`parity/dump-graphbackend.js`（1283 行，七段 A–G）→ `graphbackend-golden.json`
  （326KB / **230 用例**，md5 `ebda7c8f834d907a241fc627f9495b43`，已实测重跑逐字节相同）。
  Java 侧新增 3 个 core 测试类（`HugeGraphClientConfigTest` / `HugeGraphClientTest` /
  `HugeGraphSchemaTest`）+ 夹具 `GraphBackendGolden`。测试数 694 → **741**
  （core 471→521 / server 223→220，差额是 `UriEncoding` 连测试一起下移）
- **事件时钟**（本批新增）：`Date.now()` 绑到**出站请求次数**（每发一个请求 +1ms），
  于是 `waitTask` 的轮询次数与 `HG_TASK_TIMEOUT` 的触发点都可复现，`durationMs` 不再是墙上时间
- **`defer()` 机制**（本批新增）：G 段 `backendContract` 的 5 条**显式延期**到 2C-2b-2
  （`GraphBackends` 注册表还没建）。延期名必须在 golden 里真实存在，写错就红——
  既不放过漏测，也不逼着本轮造半成品。（**2C-2b-2a 已撤销这批延期**，`graphbackend-golden.json`
  的九段 263 条自此全部有 `assertCase`；2C-2b-2b 又把它扩到 305 条）
- **零新增依赖**：HugeGraph 按既定选型走 `HttpTransport` 直连 REST，不引 `hugegraph-client`
- 修掉 **2 个真实移植 bug**（台账 #101–#102）：`getTask` 漏了 Node 的 `allowErrorBody:true`
  → 任务 404 时抛 `HG_HTTP_404` 而不是返回 `{found:false}`，`waitTask` 的 `not-found` 出口
  **整条消失**；`HugeGraphSchema` 的四张 `List<String>` 声明在引用它们的 `ArrayNode` 常量**之后**
  （编译期不报错）→ 首次加载该类即 `ExceptionInInitializerError`。
  两条都是「编译通过 + 上一轮全绿」发现不了的，只有 golden 逐字段对拍能揪出来

**Phase 2 批次 2C-2b-2a（已交付）**

图后端**主体层**：HugeGraph 通道的 `deployDocument` 全流程 + 后端注册表 + Neo4j 的 Cypher 常量层。
本批同样**不新增任何端点**（后端是 `/deploy-graph` 的实现件，装配与编排在 2C-2c）：

- `core/backend/HugeGraphBackend`（1289 行 ← `hugegraph-backend.js` 679 行）：`clientForTarget`
  （url 只从 target 取，`graph`/`graphspace`/`user`/`password`/`apiStyle` 五项回落 `HUGEGRAPH_*`）、
  `buildHugeGraphRows`（树 + 向量三层 + 场景元数据按 `sceneId` 合并进 Scene 顶点、`sceneId` 去重）、
  `collectCounts`（9 条计数脚本）、`deployDocument` 全流程
  （`connecting → schema → cleaning → vertices → edges → [vectors → prune] → closure → done`）：
  7 条错误出口、增量分支（只写 diff 点名的顶点/边/向量 + `nodeIdDrift` 清理）、
  `storeEmbedding` 时 SceneText 批上限夹到 50、`replaceEdgeWithProps`
  （**先 drop 再单条 upsert**，因为批量边接口对已存在的边是幂等跳过且不覆盖属性）
- `core/backend/GraphBackends`（142 行 ← `contract.js` 79 行）：照 `VectorStores` 的**实例式**
  注册表。`backendIdOf`（10 种 target 形态，缺省与空白一律回落 `neo4j`）、`validateBackend`
  的两级校验、`registerBackend` / `unregisterBackend`（会 trim）/ `resolveBackend`
  （自定义**可遮蔽**内建 id，内建工厂每次新建实例）/ `listBackends`（去重、内建在前）
- `core/backend/Neo4jBackend`（250 行 ← `neo4j-backend.js` 922 行的**常量层**）：11 条 Cypher
  **逐字节**对齐 + `PRE_CLEAN_BATCH_SIZE=2000`、`RELATION_LABELS` 白名单、
  `relationCypherForType` / `treeCypherForType`（label 在 Cypher 里**不能参数化**，
  白名单是唯一防线）、后端形状。`deployDocument` **当时**抛 `UnsupportedOperationException`
  并指向 2C-2b-2b（**2C-2b-2b 已翻正**，`Neo4jBackend` 现为 1749 行）
- `DeployRequest` 补 6 个键（`mode` / `diff` / `clean` / `storeEmbedding` / `template` / `client`）；
  `clean` 与 `storeEmbedding` 保持 `JsonNode` 原样，因为 Node 的判据是 `!== false` 与 `=== true`
  这种**严格布尔**比较；`VectorStore.sample` 的默认实现改成返回 null（对应 Node 的
  `typeof store.sample === 'function'` 能力探测，只有 `milvus-store` 有）
- 对拍设施：`parity/dump-graphbackend.js`（1283 → **1866** 行，七段 → **九段 A–I**）→
  `graphbackend-golden.json`（326KB / 230 用例 → **628KB / 263 用例**，
  md5 `a6e2491e6c0f1ba7a7cb6388ac3f6582`，已实测重跑逐字节相同）。Java 侧新增 3 个 core 测试类
  （`HugeGraphBackendTest` / `Neo4jBackendTest` / `GraphBackendsTest`）。
  测试数 741 → **778**（core 521→558 / server 220 不变）。G 段的 `defer` **已撤销**，
  守卫迁到 `GraphBackendsTest`（覆盖状态是跨类静态 Map，JUnit 不保证类间顺序）
- **最小内存 HugeGraph 模拟器**（本批新增，生成器与 Java 测试各一份）：顶点与边**真的存下来**，
  计数 / ids / values / elementMap 全部由「实际写入了什么」算出，于是 H 段 27 例里有 **7 条真的
  走通了闭合校验**（`closure.ok=true`）而不是「忠实记录一次失败」。三条口径必须照抄真实
  HugeGraph：`.count()` 回**数组** `[N]`、`hasLabel` 的**单双引号都认**、
  `/graph/edges/batch` 对已存在边**幂等跳过且不覆盖属性**
- **零新增依赖**：Neo4j 按既定选型走 HTTP tx 端点（**已在 2C-2b-2b 落地**），不引 `neo4j-driver`；
  `HugeGraphBackend` 的三处运维告警用 JDK 自带的 `System.Logger`，保住 `core` 的零依赖
- 修掉 **3 个真实移植 bug**（台账 #114–#116）：`prune` 进度事件多出 `done:0/total:0` 两个键
  （Node 那一条是字面量 `{provider}`，前端会显示成 `0/0`）；`capabilities()` 每次 new 一个
  `ObjectNode`（Node 用 `Object.freeze` 锁死）；批大小回落值写成 **1** 而不是 **300**
  ——最后这条不会让任何测试报错，只会让「没传 batch」的部署退化成每批一行、
  几万个顶点就是几万个请求

**Phase 2 批次 2C-2c（已交付）**

部署**写路径**整条落地：SSH 隧道 SPI + `graph-deployer` 编排 + 进度状态机 + 两个写端点。
HugeGraph 通道端到端可用（**当时**Neo4j 写入主体仍缺，随 2C-2b-2b 补齐）：

- `core/deploy/GraphDeployer`（547 行 ← `graph-deployer.js` 340 行）：`resolveDeployDocument`
  （draft / version / 预置向量三种来源）、`vectorizeMaterials` 接线、`buildPrebuiltVectorRows`、
  `deployDocumentToTarget`、`deployGraph`（素材**只向量化一次** → 逐目标导入 → `{graphId,results,failed,failures}`）
- `core/source/SceneMaterials.vectorizeMaterials`（← `scene-text-exporter.js`）：`Embedder` **必须注入**
  （`core` 没有全局 embedding 单例），返回 `{embedded, stats}`
- `server/service/SshTunnels`（380 行 ← 三份 `*-ssh-tunnel.js` 共 398 行）：三条通道合成**一张**
  显式映射表（`Descriptor`：直连 URL 键 / env 前缀 / 默认端口 17687·18080·19531 / debug 开关键），
  状态机逐字对齐 Node——直连优先 → 单例复用 → 端口已被占用则复用 → 建连 → 监听失败视为已有隧道
- `server/spi/SshTunnelTransport` + `SshTunnelSpec` + `server/adapter/MinaSshTunnelTransport`
  （253 行，Apache MINA SSHD）+ `config/SshTunnelConfiguration`（`@ConditionalOnClass(SshClient.class)`）：
  **本批唯一新增依赖**，`<optional>true</optional>` 且 exclude 掉 `jcl-over-slf4j`
  （sshd 父 POM 钉 1.7.32，与 Spring Boot 3 的 2.0.16 冲突）
- `server/service/DeployStepPlan`（301 行）：`DEPLOY_STEP_PLAN`（hugegraph **十阶段** / neo4j **九阶段**，
  ⚠ 上游同步轮 4 起 hugegraph 在 `prune` 与 `closure` 之间多一个 `reconcile`；`mode=full` 时两边都滤掉 `diff`，hugegraph 另滤 `reconcile` ⇒ 八 / 八）+
  `initDeploySteps` + `applyTargetStep`（`note` 用 ` · ` 拼、`detail` 排除四个键）
- `server/service/DeployService`（81 → **910** 行）：`deployGraph`（九步校验链 + 三条隧道 + 增量基线 +
  `deployId` 生成 + 后台作业）、`deployPreview`（逐目标基线预演 + diff + hints）、
  `runDeployJob` / `applyProgress` / `writeAudit`。**时钟、随机数、作业 Executor 全部可注入**
- `server/service/ServerBaselineReader`（257 行）：`readServerBaseline` 的 HugeGraph 通道
  （四次 Gremlin 用 `Promise.all` 语义**全部发起**再收第一个错）；Neo4j 通道**当时**降级为「无基线」（2C-2b-2b 已接通）
- `server/service/DeployOrchestrator`：路由层只认这个单方法接口，生产实现是 `GraphDeployer::deployGraph`
  的方法引用——宿主可整体替换（换成 MQ / 工作流驱动的异步部署）
- 端点：`POST /deploy-graph`、`GET /deploy-preview`（**完整交付**）。无条件 501 出口 9 → **7**，
  `/api/org-graph/*` 的 51 个组合里已实现 **44** 个
- 装配面：`GraphBuilderServerConfiguration` 从 8 个 `@Bean` 增到 **16 个**，部署链路一条不缺；
  `core` 侧**零 Spring 注解**，env 视图由 `deployEnv(properties)` 翻译成 `Map<String,String>`
- 对拍设施：`parity/dump-deployer.js`（六段 A–F，**117 用例**，一次写两份）→
  `deployer-golden.json`（229KB / 59 例，md5 `507df6c8986a56b1854052dda6e2ed4c`）+
  `deployer-routes-golden.json`（135KB / 58 例，md5 `c4d99bb685f0ccc1490571ec661faf39`），
  已实测**重跑与提交版逐字节相同**。Java 侧新增 1 个 core 测试类（`GraphDeployerTest`，10 例）+
  4 个 server 测试类（`SshTunnelsTest` 7 / `DeployProgressStateMachineTest` 3 /
  `DeployRoutesEndpointTest` 3 / `ServerBaselineReaderTest` 6，共 19 例）+ 夹具 `DeployerRoutes`。
  测试数 778 → **807**（core 558→568 / server 220→239）
- 修掉 **3 个真实移植 bug**（台账 #119–#131 共 13 条）：`ServerBaselineReader` 原本第一次读失败就
  返回，而 Node 的 `Promise.all([四读])` 在**数组字面量求值时**就已把四次 Gremlin 全发出去（#121）；
  `opts.url` 原本用空串兜底，而 Node 那六个入参里**只有 `url` 没有 `|| ''`**，未配置时是
  `undefined`、`JSON.stringify` 会把**整个键丢掉**（#122）；模板转发多带了一个键（#119）
- **1 条显式延期**（**2C-2b-2b 已撤销并真跑通**）：`previewRemoteBaselineOk`
  （Neo4j 服务器基线回读）。等价性依据曾是 `previewRemoteBaselineFails` 与
  `previewRemoteBaselineEmpty` 两条 golden 响应**逐字节相同**；golden 键名沿用
  `…_DEFERRED_2C2b2b` 后缀（改名会动 md5）

**Phase 2 批次 2C-2b-2b（已交付，Phase 2 就此收尾）**

Neo4j 后端的**写入主体**落地，两条图后端通道对等。本批**不新增端点、不新增依赖**，
但解除了 `/deploy-graph` 配 `targets:["remote"]` 时的失败，并撤销 2C-2c 那条延期用例：

- `core/backend/Neo4jBackend`（250 → **1749** 行 ← `neo4j-backend.js` 922 行）：
  `deployDocument` 全路径（事件顺序 `connecting → cleaning → indexing → vectors →
  vectorIndex → tree → sceneMeta → closure → done`，九步计划与 HugeGraph 的十步**不同序**，
  `guards` 在 `connecting` 之前）、`readGraphState`（节点 / 边 / 场景 / 场景文本四类分页读回，
  形状与 HugeGraph 侧对齐以共用还原适配器）、`readPaged`（2000 一页 + 单页失败**重建 session**
  重试 5 次 + `1500×(attempt+1)` 退避 + 只对连接类错误重试 + `skip` 上限 500000 安全阀）、
  `preClean`（分批删净，安全轮次上限 `ceil(2e6/batchSize)`）、`deleteByCypherIds`（批 500，
  **Node 未导出**）、索引族（`ensureIdIndex` / `findVectorIndex` / `waitIndexOnline`，
  120 轮 × 2s）、`probeEmbeddingConsistency`（模型一致性自检，**仅告警不阻断**）、
  `SCENE_UPSERT_CYPHER`（Node 内部常量，Java 侧保持 **private**，否则导出面反射会多一项）；
  公开那 11 条 Cypher 常量**一字未动**
- `core/backend/Neo4jDriver`（167 行，SPI）+ `Neo4jHttpDriver`（436 行）：按既定选型
  **不引 `neo4j-java-driver`**，走 Neo4j 的 HTTP transactional API，传输复用已有的
  `HttpTransport`。⚠ `bolt://` / `neo4j://`（含 `+s` / `+ssc` → `https`）会被**重写成
  `http(s)://…:7474`**，所以 `NEO4J_SSH_FORWARD_PORT` **必须是 7474**（沿用 Node `.env`
  里的 7687 会连不上，日志里搜「已重写为 HTTP 通道」可确认）
- 装配：`ServerBaselineReader` 新增 `Neo4jStateReader` 注入点 + 5 参构造器，
  `withTransport(...)` 接真的 `Neo4jBackend::readGraphState`，`remote` 通道的服务器基线回读
  就此接通（两条通道**共用** `GraphServerBaseline.documentFromHugeGraph`）；
  `GraphBuilderServerConfiguration.deployEnv` 补 `NEO4J_DEPLOY_DATABASE`
  （HTTP tx 按库名拼 `/db/{db}/tx`，缺了会一律打到默认库上）
- 对拍设施：`parity/dump-graphbackend.js`（1866 → **2549** 行）→ `graphbackend-golden.json`
  （628KB / 263 用例 → **1.06MB / 305 用例**，md5 `61f7b596b6d0dd84b49612ae805c5671`，
  已实测重跑逐字节相同）。I 段从「静态常量」扩成 **I-2 段 42 例动态 golden**——
  Node 侧把 `require.cache` 里的 `neo4j-driver` 换成假 driver，记录有序的
  `(cypher, params)` 序列 + `progress` 事件流 + `summary` + session/tx 生命周期计数，
  退避与轮询用记录型 sleeper 替代真等。Java 侧新增 2 个 core 测试类
  （`Neo4jBackendDeployTest` 42 例 golden / `Neo4jHttpDriverTest` 21 例非 golden）。
  测试数 807 → **852**（core 568→611 / server 239→241）；`deployer-golden.json` 与
  `deployer-routes-golden.json` 两份 md5 **未变**，全仓 `defer(...)` 调用点**清零**
- 修掉 **2 个真实移植 bug**（台账 #133–#134）：`Neo4jHttpDriver.postRaw` 拼 `statements`
  数组时漏了 `body.add(item)` → 每条请求都发**空语句数组**（连得上也什么都写不进去，
  只在闭合校验时炸「计数全 0」）；`rewritePort` 对**空 authority** 返回 `":7474"` →
  `httpBaseUrl("bolt://")` 得到 `http://:7474` 而不是报 `NEO4J_URL_REQUIRED`。
  两条都是新写的传输层自检揪出来的，golden 抓不到。另登记 **1 处刻意偏离**（#132）：
  Node 在 `steps.vectors=false` 且 `prebuilt.tree` 缺席时引用块级 `vectorRows`
  （`neo4j-backend.js:692`，该 `const` 在 621 行就已出块）必然 `ReferenceError`，
  Java 改读 `prebuilt.vectorRows`——这是显然的设计意图
- **Phase 2 就此收尾**：`/api/org-graph/*` 的 51 个组合里已实现 **44** 个，
  剩 **7 个无条件 501** 全属 Phase 3；条件性 501 已归零

**Phase 3 批次 3A（已交付，零新增端点）**

AI 建图链路的**地基**：离线模型适配层（内网 ccbNewClient 信封协议）+ LLM 路由收口。
3B–3E 的每个端点都要经 `callLLMJson` 出网，先不收口这一层，后面四批会各自打一遍桩、
且桩与桩之间必然漂移：

> ⚠ **本节的内网信封模块已在 SPI 改造中整体删除**：`core/llm/offline/` 11 个类、`OfflineEmbeddingClient`、`ClasspathOfflineConfigStore`、两份 `offline-model.json`、`MODEL_MODE` / `OFFLINE_MODEL_*` 四个环境变量与 `graph-builder.llm.mode` + `offline-*` 五个属性都不在了；私有接口改走 `docs/04-integration-guide.md` §4 的四个 Bean 覆盖点（删除清单见 `docs/01-module-mapping.md` 顶部那段）。以下是当时的交付记录，不再代表现状。

- `core/llm/offline/` 11 个类（← `tools/offline-model/*` 8 文件 1126 行）：`OfflineModel` 门面
  （13 个出口方法与 Node 一一对应）+ `OfflineModelSettings`（`MODEL_MODE` 唯一开关，public 模式**零 IO**）
  + `OfflineModelConfig`（内置文件 → `OFFLINE_MODEL_CONFIG` → `OFFLINE_MODEL_CONFIG_JSON` 三层合并）
  + `OfflineModelError`（五个错误码 + 200 字 snippet）+ `OfflinePaths`（迷你路径解析器，
  含 `a[0].b` / `a["x"]` / 非数字下标返回数组本身这些 JS 边界）+ `OfflineEnvelope`
  （外层 `header.status` / `response[0].status` 双状态 + 内层二次 JSON 解析）
  + `OfflineTransport`（form POST + 只重试 `HTTP_ERROR` + `attempt*200ms` 退避 + 公平信号量限流）
  + `OfflineChat`（txCode `NZKA08`）+ `OfflineEmbedding`（txCode `NZK101`，**按 id 还原顺序**，
  id 不回显时按序回落且只 warn 一次）
- `core/llm/LlmRoutes`（← `config/api-keys.js` 241 行）：17 条内置路由 + 自定义网关 +
  2 条离线伪路由，**键序与缺省键都是契约**（`qwen-plus` / `qwen-vl` 没有 `model` 键，
  `siliconflow-embedding` 的 `dimensions` 只在 qwen3-embedding 系列上出现）
- `core/llm/RoutedLlmClient`（← `tools/llm-client.js` 110 行）：公网 / 自定义网关 / 离线
  **三种模式一个入口**，与 Node 的单一函数一一对应（刻意不拆 `OfflineChatLlmClient`）。
  三处 Node 硬编码口径原样保留：`temperature` 恒 0.2、公网恒 `https:443`、`max_tokens` 走真值判定
- `core/embedding/OfflineEmbeddingClient`：装饰器，`provider=="offline"` 时转
  `OfflineModel.embeddings`，否则原样委托（← `embedding-service.js:168` 的离线分支）
- 装配面：`GraphBuilderProperties.Llm` 新增 `offlineConfigPath` / `offlineConfigJson` /
  `offlineBuiltinConfigPath`（默认 `config/offline-model.json`）/ `offlineDebug` / `providerKeys`；
  `GraphBuilderServerConfiguration` 新增 `offlineConfigStore` + `offlineModel` 两个 Bean，默认 `LlmClient` 按
  `llm.apiKey` 是否非空在 `OpenAiCompatibleLlmClient` 与 `RoutedLlmClient` 之间二选一，
  `embeddingService` 不再硬传 `null` 路由
- **零新增依赖**：传输继续走既有 `HttpTransport` SPI，日志用 JDK `System.Logger`
- 端点：**0**（7 个无条件 501 出口位置未变，归 3B–3E）
- 对拍设施：`parity/dump-offlinemodel.js`（十段 A–moduleSurface，**287 用例**）→
  `offlinemodel-golden.json`（md5 `667f28fa013e0fe1f9177d0b91a5e0fb`，已实测重跑逐字节相同）
  + `fixtures/offline-model.json`（Node `config/offline-model.json` 的副本，测试**不再依赖
  Node 仓库路径**，Node 改了内置配置而 Java 没跟上时直接红）。Java 侧新增 10 个 core 测试类。
  测试数 852 → **968**（core 611→727 / server 241 未变）；`graphbackend-golden.json` 与
  `deployer-golden.json` 两份 md5 **未变**
- 修掉 **1 个真实移植缺陷**（台账 #141）：`OfflineModelSettings.channelDescription` 把
  `origin/pathname/model/mode/txCode` 过了 `JsonValues.jsText`，而 Node 的 `describe()` 是
  **原样透传**——配置写 `"txCode": null` 时 Java 给 `""`、Node 给 `null`，健康检查里两者含义不同。
  另在生成器侧修掉 **4 处夹具失真**（#137–#140），其中一处让 11 条 golden 记录全是同一条报错
  （`buildInnerPayload` 的用例漏了 `messages`，采样参数/passthrough/四个开关**一个分支都没走到**）
- 登记 **6 处刻意偏离**：`DEFAULTS` 被 `deepMerge` 写脏（Node 的模块级全局状态污染，
  Java 不复刻）、离线 `postForm` 不设 `Content-Length`、`choices` 缺失时 Java 返回空正文
  而不是 V8 的 `TypeError`、信号量交错顺序不对拍、日志不进 golden、不拆 `OfflineChatLlmClient`

**Phase 3 批次 3A 收尾（3A-2，已交付，零新增端点）**

主体交付后复查「宿主真按 `docs/04` 接进去会发生什么」，发现四处会让**内网部署静默半瘫**
的缺口，本轮补齐（台账 #144–#147，测试 968 → **986**，core 727 未变 / server 241→**259**，
类数 86→**89**）。四处都在装配层与出口层，`core` 的 287 例 golden 与
`offlinemodel-golden.json` 的 md5 **一字未动**：

- **#144 内置离线配置在 jar 里无处可寻**：Node 的 `BUILTIN_CONFIG_PATH` 随仓库发布
  （Dockerfile `COPY config ./config`），所以只配 `MODEL_MODE=offline` 就能跑；Java 侧
  `offlineBuiltinConfigPath` 的默认值 `config/offline-model.json` 是个**文件系统相对路径**，
  而 server 的资源目录里当时只有 `application.yml` —— 结果是 `PathOfflineConfigStore`
  读不到 → `problems:["配置文件不存在：…"]` → `config == null` → **chat 与 embedding 两条通道全禁用**。
  修法：把 Node 那份配置逐字节复制进 `graph-builder-server/src/main/resources/config/`，
  新增 `server/adapter/ClasspathOfflineConfigStore` 承接第三级来源。
- **回落只认内置路径**（#144 的设计约束）：`store.load(path)` 这一层分不清「第二级」与
  「第三级」——两者都只是一个路径字符串。所以 classpath 兜底**只在路径逐字等于
  `offlineBuiltinConfigPath` 时生效**；宿主显式配的 `OFFLINE_MODEL_CONFIG` 读不到时
  **原样透传文件系统那条错误**，绝不悄悄换成 jar 里的默认端点（那会让 ConfigMap 挂载失败
  完全不可见，服务看起来"离线通道正常"、实际连的是仓库里那份内置网关）。
- **#145 `application.yml` 缺 3A 的 env 绑定**：文档 §7 承诺「环境变量名已对齐 Node 版，
  可直接复用现有 `.env`」，但 `OFFLINE_MODEL_CONFIG` / `_CONFIG_JSON` / `OFFLINE_MODEL_DEBUG`
  与 12 个厂商密钥键**一个都没绑**。Spring 的宽松绑定只认
  `GRAPH_BUILDER_LLM_OFFLINE_CONFIG_PATH` 这种形式，所以宿主沿用 Node 的 `.env` 时
  这些变量根本不会生效——`provider-keys` 漏一个键就是**静默降级**（路由表退回默认端点）。
  现已逐个补齐。
- **#146 `llm.offline-debug` 属性当时不存在**（文档写了、代码没有）。补成真属性，
  类型刻意用 `String`：Node 的判据是「非空即真」（`"0"` 也算真），而 Spring 会把 `"0"`
  绑成 `false`——与 `Deploy.SshTunnel.debug` 同一个取舍。
- **#147 `/healthz` 漏了离线自检出口**：Node 的 `server.js:82` 是
  `if (offlineModel.isOfflineMode()) health.models = offlineModel.describe()`，
  而 Java 的 `HealthController` 只返回 `{ok, service, time}` 三键。3A 主体把 `describe()`
  接到了伪路由与错误文案上，**唯独漏了这个出口**——于是「配置读不到 ⇒ 两条通道全禁用」
  在健康检查里**完全不可见**，探针看到的是一个正常的 200。这条是本轮唯一的
  **已交付端点的响应壳差异**（契约面变更，见 `docs/02-api-contract.md` §1）。
- 回归看门狗三个类共 **18 例**：`server/adapter/ClasspathOfflineConfigStoreTest`（10 例）、
  `server/web/HealthControllerTest`（5 例，钉 `/healthz` 的三种形状：公网三键 /
  离线四键且通道 enabled / 离线但配置读不到时 `problems` 非空且通道 disabled——
  最后一条是**反静默**断言）、`server/config/ServerConfigurationWiringTest`（3 例，
  用 `ApplicationContextRunner` 把**整张 Bean 图**拉起来——非 web 上下文、一个端口都不绑。
  本仓其余测试一律直接 `new` 被测对象，「Bean 之间的依赖关系」此前**没有任何用例经过**；
  `HealthController` 改成构造注入 `OfflineModel` 之后这个盲区就是真实风险：
  单测全绿、宿主一启动就 `UnsatisfiedDependencyException`。后两条用例直接从
  `graph-builder.llm.mode=offline` 这一个属性走到 `/healthz` 的四键响应，
  是「开箱可用」在**真实 Spring 装配**下的证明；其中一条还挂上
  `ConfigDataApplicationContextInitializer` 把 `application.yml` 真读进来，
  验的是 `${NODE_STYLE_ENV:}` 那层间接到底通不通（#145 的正面证据：
  `DEEPSEEK_KEY=sk-probe` 能落到 `provider-keys`、`OFFLINE_MODEL_CONFIG_JSON`
  能覆盖 `chat.model` 而 `txCode` 仍取内置配置））。第一个类的要点：内置资源与 Node
  同名文件的 sha256 逐字节钉住、`MODEL_MODE=offline` 单独配置时 `describe()` 与 **Node 实跑
  输出逐字节相同**（`origin` / `pathname` / `NZKA08` / `NZK101` / `dim 1024`）、
  `endpoint.timeoutMs` 必须是文件里的 **300000** 而不是 `DEFAULTS` 的 120000
  （这是「第三级真的生效了」的唯一可观测证据）、宿主路径不回落、公网模式仍是零 IO 死路径、
  yml 的 12 个 `provider-keys` 键名逐个断言。**已实测**：把 jar 内那份资源移走后 4 条立刻红，
  其中就包含「两条通道 enabled」那条。
- ⚠ 内置配置现在有**三份副本**，改一处必须改三处：Node 的 `config/offline-model.json`
  （事实来源）、`graph-builder-core/src/test/resources/fixtures/offline-model.json`
  （core 对拍夹具，由 golden md5 间接钉住）、`graph-builder-server/src/main/resources/config/offline-model.json`
  （运行时第三级来源，由 sha256 直接钉住）。三者当前逐字节相同（md5 `e229d656…`）。

**Phase 3 批次 3B-1（已交付，2 个端点）**

`tools/graph-quality-tools.js`（290 行）的**七个纯函数**全量移植，`/fill-gaps` 与
`/resolve-entities` 从无条件 501 变成真实现。这是 Phase 3 里**唯一不依赖模型输出结构**的一批：
`/resolve-entities` 零模型调用，`/fill-gaps` 虽然出网但**回包解析与白名单套用全是确定性的**，
所以整批仍走 golden 逐字对拍（**306 例**），不需要「录制 LLM 响应 + fixture 回放」：

- `core/quality/GraphQualityTools.java`（860 行，← `tools/graph-quality-tools.js`）：
  `isPlaceholderValue`（占位符真值表：12 个占位词 + 数组**逐项判**、`0` 不算占位）、
  `nodeLabel`（`name` → `title` → `goal` → `id` 的回落链）、
  `collectFillGaps`（**只看必填字段**，`cap||40` 回落，双层循环都带 `gaps.length < limit`
  ⇒ 截断**落在节点中途**）、`buildFillPrompt`（**整段 prompt 逐字对拍**，`sourceText` 按
  30000 字截断，当前值走 `JSON.stringify` 于是 `undefined` 变字面量 `"undefined"`）、
  `parseFillResponse`（围栏 → 顶层数组 → `fills` 键 → **大括号切片兜底**四层容错）、
  `applyFills`（四道白名单 + 五种**逐字**拒绝理由、`multi_enum`/`tags` 切分、
  `evidence` 200 字截断、不改入参）、`normalizeNodeName`（全角折半 / 尾标点剥离 /
  空白折叠 / 小写化）、`resolveDuplicateNodes`（信息量排序、边重定向与三类计数）
- `server/service/GraphToolsService.java`（190 行）：两个端点的门面。分工**刻意不对称**——
  `/resolve-entities` 模板缺失/损坏被**吞掉**仍 200，`/fill-gaps` 则直接 500
  `ORG_GRAPH_TEMPLATE_MISSING`（没有 schema 就无从判断哪些字段该填）、模型未配置 503
  `ORG_GRAPH_LLM_UNAVAILABLE`。**校验顺序是契约**：document → asset → template → LLM；
  **无缺口时压根不调模型**，但「模型未配置」的判定在缺口计算之前 ⇒「无缺口 + 无模型」仍是 503
- 端点：**2 个**（`POST /fill-gaps`、`POST /resolve-entities`，各加一个 `?asset=` 查询参数，
  与既有端点同一套 body 优先合并口径）。无条件 501 出口 7 → **5**，两个都**不写盘**
  （`document` 只回给调用方），灰度粒度与 `/parse-document` 同级
- **零新增依赖**：七个纯函数只用 Jackson，路由面复用批次 3A 的 `LlmClient` SPI
- 对拍设施：`parity/dump-qualitytools.js`（767 行，八段 A–H）→ 两份 golden
  （`qualitytools-golden.json` 256KB / **273 例**，md5 `11fd0bd1ec53054ce998d53ecd8eded3`；
  `qualitytools-routes-golden.json` 46KB / **33 场景**，md5 `a1f8ae42187b2448cb60417a45a9f494`），
  已实测两跑逐字节相同。Java 侧新增 5 个 core 对拍类（68 个方法）+ 2 个 server 端点类
  （13 个方法），每个类都在 `@AfterAll` 里跑**双向覆盖守卫**（段大小 + 逐例登记；
  H 段按 `resolve` / `fill` 两个前缀分给两个类）。测试数 986 → **1067**
  （core 727→**795** / server 259→**272**），类数 89 → **96**；两份既有 golden 的 md5 **未变**
- 修掉 **2 个真实的语言运行时差异**（侦察阶段识别、golden 事后证实，都已实测反向验证）：
  **#148 JS 的宽空白集**——JS 的 `\s` 与 `trim()` 认 U+00A0 / U+3000 / U+FEFF / U+2028 等，
  Java 的**都不认**，于是带不换行空格的节点名两侧归一出不同结果（该合并的不合并）、
  值为 `"待补充\u00a0"` 时一侧判占位一侧判有值，**两处都静默**；修法是自建 `JS_SPACE` +
  `jsTrim()`。**#149 `JSON.parse` 比 Jackson 默认严格**——Jackson 的
  `FAIL_ON_TRAILING_TOKENS` 默认关，读完第一个值就停，而 `parseFillResponse` 的
  「大括号切片兜底」正是靠这次**失败**才触发；放宽就会把「带解释文字的模型回包」整套采纳进草稿
  （`/fill-gaps` 是写路径）。另在生成器侧修掉 **4 处夹具失真**（#150），其中一处让
  `keptNameChangesAfterMerge` 想钉的语义**压根没发生**（kept 节点选错，合并没改到 `name`）
- 登记 **1 条边界**（#151）：H 段的**输入取自 golden 本身**，所以扰动输入字段不会让测试变红、
  只有扰动输出才会——数据驱动对拍的固有属性，输入的正确性由 A–G 段在 core 侧独立钉住。
  另有 3 条 `null` 用例按 #104 手法**双向登记**（Node 抛 V8 `TypeError`、Java 不崩）
- **4 处反向验证已实测**（证明 golden 在承重）：改 core golden 一个归一化期望值 → 2 红；
  改 routes golden 的 `warnings` 计数 → 2 红；`jsTrim` 换回 `String.trim()` → 2 红；
  `STRICT_JSON` 关掉 `FAIL_ON_TRAILING_TOKENS` → 2 红

**Phase 3 批次 3B-2（已下线，撤回）**

> ⚠ **后续版本已整体撤回**：`POST /audit` 端点、`GraphAuditService`、`AuditEndpointTest`、
> `GraphAuditRoutes` 与 `graphaudit-routes-golden.json` 均已删除。AI 审计仅保留画布
> → AI辅助审核编辑所用的 `POST /audit-stream`（见批次 3E-2）。以下仅为历史记录。

`tools/graph-audit.js`（1220 行）**全量移植**，`/audit` 从无条件 501 变成真实现。
这是 Phase 3 里**确定性逻辑体量最大**的一批：18 类 finding 的规则、prompt 的三段拼装、
大图分治编排全是确定性的，只有模型回包的**自由文本内容**不可对拍——所以整批仍走
golden 逐字对拍（**271 例**），不需要「录制 LLM 响应 + fixture 回放」：

- core 五个新类（Node 是一个 1220 行的模块，Java 按职责拆开）：
  `quality/GraphAudit.java`（1219 行，`AUDIT_LIMITS` 13 个常量 + `buildContentIndex` +
  `deterministicAudit`（**18 类 finding**，`category`/`issue`/`suggestion` 逐字）+
  `mergeAuditFindings`/`overlapRatio`/`severityRank` + `parseAuditResponse`）、
  `quality/AuditPrompt.java`（538 行，preamble / 节点行 / 边分布 / focus 四段 +
  小图 `buildAuditPrompt` / 分批 `buildPartitionAuditPrompt` / 全局 `buildGlobalAuditPrompt`）、
  `quality/AuditPartition.java`（275 行，`needsPartitionedAudit` / `splitComponent` /
  `partitionGraph`）、`quality/PartitionedAudit.java`（391 行，分批并行 + 跨批一致性汇总，
  **注入式 `Sleeper` 与 `executor`**，测试里同步跑完）、`quality/AssetRules.java`（185 行，
  模板派生的资产业务规则；其中 `deriveEntityTypes`/`deriveRelationTypes` 在 Node 是
  `routes/org-graph.js` 的**模块内私有函数**，生成器靠**追加导出**才拍到它们）
- `server/service/GraphAuditService.java`（141 行）：端点门面。**校验顺序与 3B-1 相反**——
  asset → template → document，所以「资产不存在 + 缺 document」报 **404**、
  「模板缺失 + 缺 document」报 **500**，都不是 400。响应恒为 4 键
  `{deterministic, semantic, stats, llm}`，分治时 `stats` 多 4 键
  （`coverage:"batched"` / `auditedNodes` / `auditedEdges` / `batches` / `batchDetail`）
- **fail-open，与 `/fill-gaps` 刻意相反**：模型不可用时端点仍 **200**，只把原因写进
  `data.llm`（`未配置 LLM API Key`）。质检是只读诊断，规则发现必须交出去；填充是写路径，
  静默降级会让用户以为补全成功了。⚠ 后果是网关「按 5xx 回退 Node」的兜底对它**完全无效**
- **成本口径**：`nodes > 1000 || edges > 1000` 触发分治，模型调用 = `批次数 + 1`、
  并发度 `auditConcurrency = 4`、每层最多 `retries = 2`（退避 `1200 → 2400ms`）。
  模型全挂时一次请求留下 `(批次数 + 1) × 3` 条调用记录——**这条计数也是对拍契约**：
  Java 侧刻意**不预判路由**，否则计数会从 6 掉到 0（#157）
- 端点：**1 个**（`POST /audit`，控制器构造 6 → **7** 参）。无条件 501 出口 5 → **4**，
  **不写盘**（findings 只回给调用方），灰度粒度与 `/fill-gaps` 同级（B 组）
- **零新增依赖**：五个新类只用 Jackson + JDK 并发原语（`ExecutorService` /
  `CompletableFuture`），路由面复用批次 3A 的 `LlmClient` SPI
- 对拍设施：`parity/dump-graphaudit.js`（1248 行，十三段 A–M）→ 两份 golden
  （`graphaudit-golden.json` 232KB / **247 例**，md5 `37adabe2834d14fc837883a6ecee8a38`；
  `graphaudit-routes-golden.json` 443KB / **24 场景**，md5 `4d2f5fc3ec98340e17750047dd0564a3`），
  已实测两跑逐字节相同。Java 侧新增 8 个 core 对拍类（86 个方法）+ 1 个 server 端点类
  （6 个方法），每个类都在 `@AfterAll` 里跑**双向覆盖守卫**。routes 那份体积大是**刻意的**：
  触发分治最便宜的输入是「2 节点 + 1001 条平行边」，4 个场景因此各带约 60KB 的 `requestBody`。
  测试数 1067 → **1159**（core 795→**881** / server 272→**278**），类数 96 → **105**；
  两份既有 golden 的 md5 **未变**
- **发现并照抄 1 处 Node 侧真实缺陷**（#152）：`partitionGraph` 的边分派处写着
  `// 悬挂端点由 schema 校验器负责` 的 `return`，但连通片 BFS **先一步**对未声明端点抛
  `TypeError` ⇒ 那句守卫是**死代码**。于是大图 + 悬挂边 = **500 `ORG_GRAPH_ERROR`**，
  而不是一条 `invalid_edge_endpoint` finding；小图路径不受影响。按判据**照抄不修**
  （修掉会让灰度期出现「同一份文档 Node 500、Java 200」的假差异），golden 双向登记
- 修掉 **3 处移植缺陷**（全部由对拍揪出）：`buildContentIndex(null)` 被误加空值守卫
  （Node 是 `(document && document.nodes) || []`，**不抛**，#155）、`auditPreambleLines(null)`
  被误加守卫（Node 直接解引用 `template.node_types`，**必须抛**，#156）、`callLlm` 预判路由
  导致模型调用计数 6 → 0（#157）
- 登记 **6 条刻意偏离**：不复刻 `CONTENT_CACHE`（WeakMap）且 `modelSource:'none'` 在 Java
  不可达（#158）、`Object.keys` 看得见而 `JSON.stringify` 丢掉的 `undefined` 键（#153）、
  生成器的 `concat` 夹具事故**刻意保留**（#154，它是唯一激活那条死代码分支的输入）、
  `onProgress` 确定而 `onBatch` 需排序（#159）、V8 整数键序 8 处（#160）、
  `parseAuditResponse` 的非字符串输入按等价字面量对拍（#161）
- **6 处反向验证已实测**（证明 golden 在承重）：`NEAR_DUPLICATE_THRESHOLD` 0.75→0.70 → 2 红；
  `DESC_PREVIEW`→40 → 2 红；首条进度挪到提交任务之后 → 8 红；`setUnlessAbsent`→无条件 `set`
  → 2 红；篡改 golden 的 `相似度0.89`→`0.88` → 2 红（还原后 md5 复核通过）；
  `splitComponent` 种子选择 `>`→`>=` → 3 红

**Phase 3 批次 3C-1（已下线，撤回）**

> ⚠ **后续版本已整体撤回**：`POST /eval-dataset` 端点、`core/eval/`、`EvalDatasetService`、
> 6 个 core 对拍类、`EvalDatasetEndpointTest`、`EvalDatasetRoutes` 与
> `evaldataset-routes-golden.json` 均已删除。以下仅为历史记录。

`tools/eval-dataset-tools.js`（654 行）**全量移植**，`/eval-dataset` 从无条件 501 变成真实现。
这是 Phase 3 里**唯一零模型调用**的一批：评测集完全由已发布图谱的声明确定性派生
（`scope_in` / `scope_out` / `acts_on_object` / `has_knowledge_answer` / `RUNTIME_BOUNDARY`），
`generatedAt` 取自 manifest 的 `published_at` 而不是当前时钟 ⇒ 同一份发布版本任何时候派生
都是**同一份字节、同一个 digest**。所以整批仍走 golden 逐字对拍（**197 例**），
既不需要「录制 LLM 响应 + fixture 回放」，也没有任何时钟 / 随机注入点：

- `core/eval/EvalDatasetTools.java`（1536 行，**新包 `core/eval/`**）：Node 的 **12 项导出**
  一一对应（`DATASET_ID` / `DEFAULT_LIMITS` 十个键 / `canonicalJson` / `digest` / `loadGraph` /
  `buildEvalScaffold` / `deriveEvalDataset` / `validateEvalDataset` / `saveEvalDataset` /
  `loadEvalDataset` / `runEvalDatasetAction` / `summarize`）+ 4 个 record。
  `CONNECTIVES` / `uniqueStrings` / `resolveManifestPath` / `buildCases` 四项 Node 也没导出，
  Java 侧同样只做**包级可见**，免得导出面偏离（`moduleExports` 用例用反射钉住「恰好 12 项」）
- `server/service/EvalDatasetService.java`（59 行）：端点门面，只构造注入 `DataPaths`
  （**不需要 `LlmClient`**）。⚠ 这是 `/api/org-graph/*` 里**唯一不读 `?asset=`** 的端点——
  Node 的路由没有 `resolveAsset(body.asset || queryAsset)` 那一步，`?asset=eval-rich`
  会被**静默忽略**而回落默认资产 `intent-graph`（golden `routes.queryAssetIgnored` 钉住）
- **唯一的结构性差别**：Node 的 `DATA_ROOT` 是模块级常量、无法注入，Java 每个方法显式收
  `Path dataRoot`，由 `EvalDatasetService` 注入 `DataPaths.dataDir()`
- 端点：**1 个**（`POST /eval-dataset`，控制器构造 7 → **8** 参）。无条件 501 出口 4 → **3**。
  五个动作 `scaffold` / `derive` / `validate` / `save` / `load` 各一种响应形状，
  **`derive` 与 `save` 绝不下发全量 case**（只回摘要 + 每类样例，防上下文爆炸）。
  ⚠ 它**会写盘**（`save` 写 `<data>/evals/`），但不动草稿 / manifest / 版本，
  且 Node 侧同样**不过 `withFileLock`** ⇒ 不受「写路径整组切换」约束，可按只读口径单独灰度
- **零新增依赖**：只用 Jackson + JDK NIO
- 对拍设施：`parity/dump-evaldataset.js`（907 行，十段 A–J）→ 两份 golden
  （`evaldataset-golden.json` 388KB / **170 例**，md5 `41d387e9d18856ca87bf29eeb0773c53`；
  `evaldataset-routes-golden.json` 40KB / **27 场景**，md5 `288a290777e67f55718c4ba7c20937e5`），
  已实测换两个不同 `--work-dir` 连跑两遍逐字节相同。**两份都自带同一份 `fixture`**
  （11 份图谱文档 + 2 个 manifest 常量）——core 与 server 不共用 test-jar，
  这样路由面与 core 面的图谱夹具**逐字节同源**，不会被「两侧各手写一份」互相掩盖。
  Java 侧新增 6 个 core 对拍类（38 个方法）+ 1 个 server 端点类（6 个方法），
  每个类都在 `@AfterAll` 里跑**双向覆盖守卫**。测试数 1159 → **1203**
  （core 881→**919** / server 278→**284**），类数 105 → **112**；两份既有 golden 的 md5 **未变**
- **发现并照抄 1 处 Node 侧真实缺陷**（#162）：`buildCases` 的 MULTI 段在 `byDomain` 为空时算
  `domains[i % 0]` = `domains[NaN]` = `undefined`，再读 `pool.length` 抛 `TypeError` ⇒
  **空图、或一张没有任何 `is_executable_leaf:true` 意图的图，`derive` 与 `save` 一律 500**
  `ORG_GRAPH_ERROR`（`scaffold` / `validate` 不受影响；小图只要有 1 个可执行叶子就正常）。
  比 #152 更容易踩到——fresh 部署与纯知识图谱都会中。按判据**照抄不修**并双向登记
- **大声登记 1 处安全隐患**（#165，Node 本来就有）：`outputDir` / `version` / `datasetId`
  都能从请求体**直通**到 `save` / `load` 的文件路径上 ⇒ 调用方可指定任意目录读写。
  净化只做在文件名那一段，`outputDir` **完全不净化**。宿主若把该端点暴露到不可信网络，
  **应在网关按白名单剥掉 `outputDir`**（`docs/04-integration-guide.md` §6.3 / §8）。
  Java 侧刻意**没有**偷偷加白名单：那会让两侧行为分叉，且让宿主误以为已经安全了
- 登记 **4 条偏离与纪律**：`undefined` 的三态在四处同时中招（#163，其中
  `derive.undefQuirk.digest` 用「在 Java 侧逐字复现 Node 的 canonical 再算 sha256」的手法
  **反证**分叉点恰好是 `templateId:undefined`）、大整数按 #158② 口径登记（#164）、
  `saveEvalDataset` 改**原子写**（#166，落盘字节完全相同）、J 段的 `reset` / `prepare`
  是**生成器里的脚本状态、golden 里没记**（#167，Java 侧照抄成两个集合 + `@Order` 并加守卫）
- **13 处反向验证已实测**：**10 处红**（`DEFAULT_LIMITS.ambiguous` 30→29 / `putUnlessMissing`
  →无条件 `set` / `slice` 的 `ToIntegerOrInfinity`→四舍五入 / 路由脚本 `RESET` 少一个场景 /
  digest 自指 / `mergedLimits` 忽略 `options.limits` / `OUTPUT_SUBDIR` `evals`→`eval` /
  `CONNECTIVES` 前两个互换 / `EvalDatasetService` 注入 `orgStorageDir` /
  `Api.failWithDetails` 把 `details` 塞进 `error`），**3 处经证明是等价变异或当前夹具不可分辨**
  并逐条给出判据（`^…$` 与 `\A…\z` 在 `Matcher.matches()` 下等价；两处 `JsCollations`→`compareTo`
  在本夹具数据上排序完全相同，collation 契约由 `JsCollationsTest` 单独钉住）

**Phase 3 批次 3C-2（已交付，1 个端点）**

> ⚠ **台账 #298 起已整体退役**：`/generate` 端点、`core/generate/`、`GenerateService`、
> 三个 core 对拍类 + `GenerateEndpointTest` 与两份 generate golden 均已删除。以下仅为历史记录。

`routes/org-graph.js` 的 `buildGeneratePrompt`（`:424`）与 `generateOrgDocument`（`:596`）
**全量移植**，`POST /api/org-graph/generate` 从无条件 501 变成真实现。这是 Phase 3 里
**第一个必须出网调模型**的端点，验收方式按 `docs/00-migration-plan.md` 的规划改成
「**录制 LLM 响应 + fixture 回放**」——模型自由文本不可对拍，但**整形与校验逻辑照样逐字对拍**：
golden 的每条 `llmCalls[]` 都记了 `{prompt, system, opts, reply, throws}`，Java 侧的桩按次序
回放 `reply` / `throws`，并把实际发出的 `(prompt, system, options)` 逐字回比 ⇒
「哪个场景喂了哪段回复」由 Node 侧录制决定，Java 不可能靠手写夹具把分叉掩盖掉。

- `core/generate/GeneratePrompt.java`（541 行，**新包 `core/generate/`**）：五条分支
  （`intent-graph-v4` 增量 / 新建、`intent-graph` 增量 / 新建、其余走通用）+ schema 段
  + 相近节点投影（V4 截整串 400 码元、IG 逐字段截 160，**两边口径不同**）+ few-shot
- `core/generate/OrgDocumentGenerator.java`（241 行）：四句 system prompt 逐字 + 回复整形
  （`trim` → 围栏剥离 `/```(?:json)?\s*([\s\S]*?)```/` → 首尾大括号提取 → **严格** `JSON.parse`）
  + 七键骨架补齐（JS 真值判定、**已有键保位、新键追加**）
- **这两个 `.java` 是机器生成的**：`parity/emit-generate-prompt.py`（573 行）与
  `parity/emit-org-document-generator.py`（289 行）从 golden 的五个「裸模板」用例里逐字提取
  那 170 多行中文文案与几 KB 的 few-shot，再生成整个源文件（连注释里的用例数都从 golden 的
  `caseCounts` 取，不写死）。**手改这两个文件会在下次重跑提取脚本时被覆盖**，要改就改脚本——
  手抄长中文文案必错且错了看不出来（对拍只会红一大片），这条路被堵死
- `server/service/GenerateService.java`（170 行）：端点门面。⚠ **响应外壳是专有的**
  `{success, document, validation}`，**不套** `{success,data}`；而这里的 `success` 是
  **校验结论**而不是「请求成功了」——产物不合法时仍返回 **200** 且 `success:false`，
  **网关不能按 `success` 判活**。校验跑的是补齐后的 `effective`，响应 `document` 写的是
  模型原样的 `wire`（数组回复时两者**分家**，#171）
- **四步校验顺序是契约**（golden 四条互为对照的场景钉住，任意一步挪位就红）：
  资产（404 / 400）→ LLM 路由（503 `ORG_GRAPH_LLM_UNAVAILABLE`）→ `description` 非空
  （400 `ORG_GRAPH_GENERATE_DESC_REQUIRED`）→ 模板加载（500）。于是「既没配模型又没给描述」
  报 **503**、既没配模型又给错资产报 **404**、模板缺失但描述为空报 **400**
- 端点：**1 个**（`OrgGraphController` 构造 8 → **9** 参）。无条件 501 出口 3 → **2**
- **零新增依赖**：只用 Jackson；模型走既有 `LlmClient` SPI，未装配 → 503
- 对拍设施：`parity/dump-generate.js`（824 行，四段 A–D）→ 两份 golden
  （`generate-golden.json` 213KB / **113 例**，md5 `8086e54ff27727c4a2afeeb7167fff28`；
  `generate-routes-golden.json` 291KB / **56 场景**，md5 `57813cdb2b7d40488d5cdbe850d2ca39`），
  已实测换两个不同 `--work-dir` 连跑两遍逐字节相同。`parity/*.js` 21 → **22**（16072 行），
  另加**首批** `parity/*.py`（2 个字面量提取脚本）。Java 侧新增 3 个 core 对拍类（20 个方法）
  + 1 个 server 端点类（10 个方法），每类都在 `@AfterAll` 里跑**双向覆盖守卫**，
  server 侧另跑**模型调用总量守卫**（`llmCallCount` / `llmSystems` / `llmOpts` 三个全局字段）。
  测试数 1203 → **1233**（core 919→**939** / server 284→**294**），类数 112 → **116**
- 登记 **4 条偏离与怪癖**：`maxTokens` 的原值透传（#168）、非字符串回复在 Java 类型系统里
  不可表达（#169）、大整数按 #164 口径的**新站点**（#170）、数组回复的 `wire` / `effective`
  分家（#171）
- **16 处反向验证已实测每处都红**：`NEARBY_LIMIT` 40→41 / `V4_NEARBY_JSON_LIMIT` 400→399 /
  V4 与 IG 两份 `SAFE_KEYS` 互换 / create 分支尾部去掉空行 / 边 few-shot 的 `properties`
  加回 `name` / `joinElement` 对 `null` 返回 `"null"` / 两处 `putUnlessUndefined`→无条件 `set` /
  `lastIndexOf('}')`→`indexOf('}')` / `parseReply` 用宽松的 `Json.read` /
  V4 增量那句 system 换成新建那句 / `GenerateService` 把 LLM 检查与 description 检查对调 /
  `DEFAULT_MAX_TOKENS` 8000→8192 / metadata 合并顺序换成 `source` 在前 /
  校验跑 `wire` 而非 `effective` / 响应 `document` 写 `effective`。
  另有 **1 处经实测是等价变异**并给出判据（`jsTrim`→`String.trim()`：本批 golden 的 56 条回复
  全是 ASCII 空白，宽空白集契约由 `GraphQualityToolsPlaceholderTest` 单独钉住，#148）。
  ⚠ **两处 `putUnlessUndefined` 一开始是绿的**——12 份模板夹具都带 `template_id` +
  `template_version`，「`JSON.stringify` 丢掉值为 undefined 的键」这条语义没有输入能激活。
  已补 `noVersion` / `noId` 两份缺键模板与 5 个用例（prompt 44→**46** / parse 53→**56**），
  补完两处都红；**routes golden 的 md5 未变**（D 段逐字节相同），两份既有 golden 的 md5 也未变

**Phase 3 批次 3D-1a（已交付，1 个端点）**

`routes/org-graph.js` 的**七个抽取辅助函数**（`chunkContent` `:945`、`buildExtractDigest` `:880`、
`readExtractCheckpoint` `:885`、`upsertExtractCheckpoint` `:893`、`pruneExtractCache` `:915`、
`setExtractProgress` `:929`、`getExtractProgress` `:933`）**全量移植**，
`GET /api/org-graph/extract-progress` 从无条件 501 变成真实现。

3D 是 Phase 3 最大的一批（`tools/graph-extractor.js` **1829 行 / 26 方法** + `POST /extract` 本体），
按依赖顺序拆成 3D-1a / 3D-1b / 3D-2 / 3D-3。**3D-1a 是它的零模型地基**：
分块、摘要、断点缓存、进度表四块**都不碰模型**，因此照旧走**确定性 golden 对拍**（147 例）——
Phase 3 规划的「录制 LLM 响应 + fixture 回放」口径只在 3D-2 / 3D-3 才用得上。

- `core/extract/ExtractChunker.java`（406 行，**新包 `core/extract/`**）：`chunkContent` 的
  **JS 全保真**移植。三处怪癖一个不落：`maxLen||2400` / `overlap||200` / `maxBlocks||10` 是
  **JS 真值判定**（`0`/`''`/`null`/`NaN` 都回落）；`remaining[j]` 的 `j` 必须是**规范数组下标**
  字符串才取得到字符 ⇒ **小数 `maxLen` 恒走硬切**；`bestCut = j + 1` 在 `j` 是字符串时是
  **字符串拼接**（`'40' + 1 === '401'`）⇒ 整段剩余一次推完。另有 `slice` 的
  `ToIntegerOrInfinity`（`slice(-5.9)` 是倒数第 **5** 个字符）、`slice(-0)` 返回整串、
  列表正则**第二个分支没有 `^` 锚**（必须 `Matcher.find()`）、`trim` 走宽空白集
- `core/extract/ExtractDigests.java`（59 行）：`buildExtractDigest` =
  `sha1(jsString(asset)|jsString(maxChunks)|(truthy?jsString:"sent")|jsString(content))`。
  摘要串里**用 `|` 当分隔符而各段又不转义** ⇒ 存在构造碰撞的可能，这是 Node 既有设计，
  golden 用 `pipeCollisionSame` **把这个性质本身钉住**（不悄悄「修好」）
- `server/service/ExtractCacheStore.java`（287 行）：断点缓存 `extract-cache/<sha1>.json` 的
  `read` / `upsert` / `prune`。`read` 的三重守卫一律回 `null` **不抛**（`docs:{}` 算有缓存、
  `docs:null` 算没有）；`upsert` 遇到没有 `docs` 的旧文件**整份丢弃**回骨架，
  有 `docs` 则**自定义键与既有键位全保**；落盘是 `JSON.stringify` 紧凑形态、**无末尾换行**；
  `prune` 的 `/\.json$/` 在 Java 侧必须写成 **`\.json\z`**（#174）。
  内嵌 `TestableClock` 把 `Date.now()` 变成可钉的接缝
- `server/service/ExtractProgressRegistry.java`（155 行）：jobId → 进度的进程内 Map，
  30 分钟 TTL（**过期顺手删掉**）、`get` 返回**同一个对象引用**（进度条要读中间态，
  不做防御性拷贝）、`set` 是 `Object.assign` 的**整对象覆盖**（漏带 `gleanTotal` 会抹掉）
- `server/service/ExtractService.java`（93 行）：`/extract-progress` 的门面。
  `data` 键序固定 `jobId, completed, total, phase, gleanTotal`，值为 `undefined` 的键**整个不写**；
  `updatedAt` 与 `extra` 的其它键**永不外泄**
- 端点：**1 个**（`OrgGraphController` 构造 9 → **10** 参）。无条件 501 出口 2 → **1**（只剩 `/extract`）。
  ⚠ `jobId` 缺参数 / 空参数都按 `String(x || '')` 折成 `""` 然后 **404**
  `ORG_GRAPH_PROGRESS_NOT_FOUND`（**不是 400**，与 `/deploy-progress` 的 `ASSET_REQUIRED` 口径**相反**）
- **零新增依赖**：分块与摘要只用 Jackson，缓存与进度表只用 JDK NIO
- 对拍设施：`parity/dump-extract.js`（725 行，五段 A–E）→ 两份 golden
  （`extract-golden.json` 124KB / **81 例**，md5 `bbce06ee2ad5074edb644317013fb054`；
  `extract-routes-golden.json` 68KB / **66 例**，md5 `33072f6ecd4dbeb01e09f8cdde6d8e49`），
  已实测换两个不同 `--work-dir` 连跑两遍逐字节相同。`parity/*.js` 22 → **23**（16797 行）。
  Java 侧新增 2 个 core 对拍类（15 个方法）+ 3 个 server 类（12 个方法），
  每类都在 `@AfterAll` 里跑**双向覆盖守卫**，C/D/E 三段另跑 `assertStepOrder`（**有序脚本**）。
  测试数 1233 → **1260**（core 939→**954** / server 294→**306**），类数 116 → **121**
- **生成器本轮改成「全声明式」**：C/D/E 三段原先只记结果、不记入参，Java 侧只能手抄夹具——
  这正是台账 #167 的盲区。现在每例把 `prepare` + `script`（C 段七个算子）/ 全实参（D 段）/
  `setup`（E 段）都写进 golden，Java 侧是**解释器** ⇒ 夹具不可能与生成器分叉
- 登记 **5 条偏离与怪癖**：`Object.keys` 看得见值为 `undefined` 的键（#172）、
  `assignUnlessUndefined` 必须用 `remove` 而不是 `skip`（#173）、
  `\.json\z` 与 `\.json$` 在 `find()` 下**不等价**（#174）、
  非对象 `docs` 桶的 TypeError vs `ClassCastException`（#175，同码不同文案）、
  Map 键的数字归一是防御性的（#176，golden 照不到 ⇒ 另写自检）
- **44 处反向验证已实测每处都红**（分块常量三处 / 句子与软边界集三处 / JS 语义六处 /
  控制流三处 / 列表正则一处 / 摘要两处 / 缓存 read·upsert 九处 / prune 六处 /
  进度表七处 / 路由面四处），另有 **5 处经证明是等价变异**并逐条给出判据
  （`> numOverlap`→`>=`、两处 `maxBlocks` 提前退出、`prune` 的文件名排序、
  `read` 的 `isObject` 守卫——最后一条是因为 Jackson 的 `.get("docs")` 对标量节点恒返回 `null`）
- ⚠ **首轮 13 处变异有 4 处跑绿，全部是夹具退化**（`maxBlocks` 默认值 / 句子边界集里的 `；` /
  列表正则的行内匹配 / 小数 `maxLen` 走进硬切——这四条路径原先**一例都没激活**）。
  第二轮又逮到 3 处。补 **15 个 A 段例 + 9 个 C 段例**后全部转红，
  两份既有 golden 的 md5 未变。这是第三次撞上同一条教训：
  **反向验证跑绿时先怀疑夹具，不要先怀疑变异**

**Phase 3 批次 3D-1b（已交付，0 个端点）**

`tools/source-model.js` 的**表格 / 路径导入四件套**（`normalizeColumnMap` `:181`、`fromRows` `:277`、
`fromPathRows` `:334`、`validate` `:761`）与 `tools/id-tree-mapper.js` 的**路径前缀建树**
（`buildDocumentFromPathTree` `:725-1042`，315 行）**全量移植**。这批**不新增端点**：
四个函数的唯一调用方是 `POST /extract`（归 3D-3），2D / 3C 都没有端点能驱动它们——
所以它照样是 `POST /extract` 的**地基**（ID 直连走 `fromRows`，路径前缀降级走
`fromPathRows` + `buildDocumentFromPathTree`）。

- `core/source/SourceModel.java`（1494 行）：新增 `normalizeColumnMap` / `fromRows` /
  `fromPathRows` / `validate` 四个导出与 public `pathSegments`。**`normalizeColumnMap` 只有 1 个参数**
  ——Node 的 `headers` 形参在函数体里从没被用到，照抄形参只会让人以为它参与了判定
- `core/projection/IdTreeMapper.java`（1734 行）：新增 `buildDocumentFromPathTree`
  （`:862`）。节点 ID = `TYPE:sha1(segments.join('/')+':'+funcId)[:10]`，
  `has_child` 边 ID = `edge:has_child:` + `hash(segments.join('/'))`（**只由子路径决定**，
  与父路径无关 ⇒ 同一条子路径在任何父下都是同一条边）
- **5 处移植期潜在缺陷主动修掉**（不是本批引入的，是给这几个函数补 golden 时照出来的）：
  `JsonValues.jsText` 用了 `String.trim()` 而不是 `jsTrim()`（#177）、
  `derived` 的三默认键必须先铺再被源字段覆盖（`Object.assign` 的落键序，#178）、
  **`normalize` 的 `pending` 口径**（#179）、`defaultColumns()` 用 `Map.copyOf` 丢了迭代序（#180）、
  `ID_FORMAT` 不能从 `matches()` 换成 `find()`（#184）。
  其中 **#179 最有价值**：Node **不给已存在的 pending 补 `schema` / `batchId`**，
  且 `typeof [] === 'object'` + `[]` 为真值 ⇒ **数组整体透传**；Java 原先无条件补两个键。
  于是 `pendingDigest = sha256(stableStringify(pending))` 跟着分叉，而 `review-apply` 用
  `pendingDigest` / `canonicalDigest` 判 `sourceChanged` ⇒ **会把已应用的审核项重跑一遍冲突检测**
  （用户看到「明明应用过了又说源变了」）。⚠ 这条不在任何已交付端点的路径上，
  是被「给 `normalize` 本体补一段 golden」这个动作照出来的
- **零新增依赖**：`SourceModel` 与 `IdTreeMapper` 只用 Jackson，纯函数、零 I/O
- 对拍设施：`parity/dump-sourcebuild.js`（976 行，五段 A–E）→
  `sourcebuild-golden.json`（664KB / 905 行 / **218 例**：A `fromRows` 60 / B `fromPathRows` 36 /
  C `validate` 20 / D `pathTree` 74 / E `normalize` 28，md5 `eaa7c00b6143f4efcf7890a2147cb160`），
  已实测连跑两遍逐字节相同。`parity/*.js` 23 → **24**（17773 行）。
  四份既有 golden（`extract-golden.json` / `extract-routes-golden.json` /
  `generate-golden.json` / `generate-routes-golden.json`）的 md5 **一字未动**。
  Java 侧新增 4 个 core 对拍类（**48** 个方法）+ 共用夹具 `SourceBuildGolden.java`；
  `assertCase` 归一时钟后逐字比、`assertCaseRaw` **不归一**（专给 4 例显式时间戳）、
  `assertTotal` 守住 `total == 五段之和 == 218`，每类 `@AfterAll` 跑**双向覆盖守卫**。
  测试数 1260 → **1315**（core 954→**1009**），类数 121 → **126**
- **生成器首版有 9 个「用例名与内容不符」的空测**，已全部修正（详见 `docs/03-parity-testing.md` §3.21）：
  5 个 `scene*` + `rootNeverGetsScenes` 传的是 `template: null` ⇒ `declared` 回落成默认字段集
  （**默认集里没有 `scenes`**）⇒ 场景块整段跳过、断言全是空的；
  `descriptionOmittedWhenEmpty` / `navigationTermsOmittedWhenEmpty` 同理。
  另外 `capabilityStopwordsDoNotRegister` 传的 `'无;-'` 走的是 **`splitComma`** ⇒ 整串是一个 token、
  不是停用词 ⇒ **登记成功**（与用例名相反）；`intentExplicitFalseOnLeaf` 的 `intent` 公式是
  `!hasChildren || record.intentExplicit === true` ⇒ **叶子恒为意图**，`false` 根本不生效。
  改挂真模板 / 改输入 / 改用例名后，D 段 66 → **74**、A 段 57 → **60**，总 179 → **218**
- 登记 **9 条偏离与怪癖**（#177–#185）：JS 宽空白集的 `jsText`（#177）、`Object.assign` 的落键序（#178）、
  `pending` 不补键 + 数组透传 + `pendingDigest` 的真值口径（#179）、`Map.copyOf` 丢序（#180）、
  合成行 `rowNumber` **恒为 2**（#181）、路径树的 `unresolved` / `ambiguous` **恒 0**（#182）、
  字符串取下标 + 9 位规范下标（#183）、`matches()` vs `find()` 的 NEL（#184，与 #174 镜像）、
  `asset_id` / `importedAt` 原值透传 + `template_ref` 的 `setUnlessMissing`（#185）
- **49 处反向验证已实测每处都红**，另有 **5 处经证明是等价变异**并逐条给出判据
  （`fromPathRows` 的 `generated_id` 死分支、`addPathRelation` 的 `target == null` 分支、
  ROOT 的 `scope_in` 去掉 `parent != null` 守卫、边端点换一种读法取同一映射、
  `if (hasRelationColumns)` → `if (true)`）
- ⚠ **首轮 5 处变异跑绿，全部是 golden 缺例**——这是第四次撞上同一条教训
  （**跑绿时先怀疑夹具，不要先怀疑变异**）：规范下标上限 9→10（补 `rowScalarWithHugeIndexColumn`）、
  三态判定顺序（补 `rowStatusDuplicateInvalidId`）、`matches()`→`find()`
  （补 `rowStatusIdWithNelTerminator`）、`referencedBy` 用 `node.funcId`
  （补 `capabilityReferencedByUsesRawCellId`）、`pathResolveTarget` 退回首段
  （补 `relationPathFallbackRequiresExactMatch`）。五例补完全部转红，
  既有 golden 的 md5 未变

**Phase 3 批次 3D-2a（已交付，0 个端点）**

`tools/graph-extractor.js`（**1829 行 / 30 个方法**）里**不碰模型的 23 个方法**全量移植成
`core/extract/GraphExtractor.java`（**2361 行**）。这批**不新增端点**：`GraphExtractor` 的唯一
调用方是 `POST /extract`（归 3D-3）。剩下 7 个出网方法（`_callLLM` / `_extractBatch` /
`_runExtraction` / `extractFromContent` / `extractFromDocsResumable` / `_repairOrphansAndGaps` /
`_discoverCrossChunkRelations`）归 **3D-2b**，那一批才用得上 Phase 3 规划的
「录制 LLM 响应 + fixture 回放」口径。

- 落地的 23 个方法分七组：**名称归一**（`normalizeEntityName` / `stripCommonSuffix` / `matchType`）、
  **条目归一与截断抢救**（`coerceEntity` / `coerceRelation` / `salvageObjects` /
  `parseExtractionResult`）、**prompt**（`extractionSystemPrompt` / `buildExtractionPrompt`）、
  **归并与冲突**（`resolveEntities` / `mergeEntity` / `detectAndResolveConflicts`）、
  **改名与乱码修复**（`normalizeMergedNames` / `repairMojibakeNames`）、
  **三条类型与唯一性守卫**（`promotePathParents` / `promoteTopLevelDomains` /
  `enforceRootUniqueness`）、**端点守卫与对齐**（`enforceRelationEndpoints` /
  `alignRelationEndpoints`）、**路径字段与善后**（`fillFieldsFromPaths` / `dropFilenameEntities` /
  `attachOrphansFromPaths` / `dropRedundantAncestorEdges`）
- **三条设计约束决定了它必须是 `ObjectNode` 而不是 POJO**：①**键序即契约**——
  `coerceEntity` 是 `name,type,description,sourceDoc,sourceChunk,confidence[,fields]`、
  `coerceRelation` 是 `source,type,target,sourceDoc,confidence`，而
  `attachOrphansFromPaths` 补的边是 `source,target,type,sourceDoc,confidence`
  （**与 `coerceRelation` 顺序不同**）、占位实体**没有 `sourceChunk`**；
  ②**就地改写**——守卫链大半是「返回 relations、就地改 entities」，换向修复还是
  **原地交换值**（键位不动）；③**对象身份**——`resolved[seen[key]]` / `entityKeep.has(e)` /
  `e !== keep` 全是**引用相等**，而 Jackson 的 `equals` 比内容 ⇒ 这些位置一律用
  `IdentityHashMap` 撑的集合
- **3D-2b 的管线顺序已经由这批钉死**（实测 Node `_runExtraction`，共 18 步）：首抽 + gleaning 合并 →
  `repairMojibakeNames` → `normalizeMergedNames` → `resolveEntities` → `detectAndResolveConflicts` →
  `dropFilenameEntities` → `fillFieldsFromPaths` → `promotePathParents` → `promoteTopLevelDomains` →
  **await** `discoverCrossChunkRelations` → `enforceRootUniqueness` → `enforceRelationEndpoints` →
  `alignRelationEndpoints` → `enforceRelationEndpoints`（**二次**）→ `attachOrphansFromPaths` →
  `dropRedundantAncestorEdges` → **await** `repairOrphansAndGaps`
- **零新增依赖**：只用 Jackson；日志走可注入的 `GraphExtractor.LogSink`（默认 JDK
  `System.Logger`，与 `HugeGraphBackend` / `Neo4jBackend` 同口径）⇒ **宿主无需注册任何 SPI**
- 对拍设施：`parity/dump-graphextractor.js`（**1411 行**，十段 A–J）→
  `graphextractor-golden.json`（259KB / 1740 行 / **254 例**：A `nameNorm` 42 / B `coerce` 38 /
  C `parse` 23 / D `prompt` 11 / E `resolve` 24 / F `rename` 34 / G `endpoints` 14 /
  H `fields` 29 / I `orphans` 18 / J `ancestor` 21，md5 `673f87af99549a0e86cb2a78da44f297`），
  已实测连跑两遍逐字节相同（**纯函数 ⇒ 不需要 `--work-dir`**）。`parity/*.js` 24 → **25**
  （19184 行）。五份既有 golden 的 md5 **一字未动**。Java 侧新增 **10 个 core 对拍类**
  （**56** 个方法，全是按 `args.op` 分派的**解释器**）+ 共用夹具 `GraphExtractorGolden.java`
  （516 行）；`assertCase` 连 **`logs` 一起比**（79 例带日志，`<syntax>` / `<parse-error>`
  双侧擦除）、`assertConstants` 逐字对拍**两张常量类型表**、`assertTotal` 守住
  `total == 十段之和 == 254`，每类 `@AfterAll` 跑**双向覆盖守卫**。
  测试数 1315 → **1371**（core 1009→**1065**），类数 126 → **136**
- **三个自描述约定**（详见 `docs/03-parity-testing.md` §3.22）：
  ①**`opts` 必须与 `args` 分开存**——被测方法就地改写入参、`resolveArgs` 只浅拷贝 ⇒
  混在一起记下的是**后置状态**；②**三个 options 哨兵**（`@schema:v4` / `@schema:hasChildOnly` /
  `@schema:none`）指代模板派生表，35KB 模板不抄进 golden；③**两个 `typeMap` 哨兵**
  （`@table:entityTypes` / `@table:relationTypes`）——Node 有**两套**常量表且值形状不同
  （`{desc, examples}` vs `{desc, example}`），没有哨兵时 Java 侧只能按用例名猜，
  实测**猜错过一条**（`matchTypeCompactDashUnderscore` 打的是关系表）
- `assertConstants()` 顺带**交叉验证了批次 3B-2 的 `AssetRules`**：golden 里的
  `v4EntityTypes` / `v4RelationTypes` 是 Node `routes/org-graph.js:240` 那两个派生函数的
  **真实输出**，Java 侧拿 `AssetRules.deriveEntityTypes` / `deriveRelationTypes` 重算后逐字比
  ⇒ 实测一致（等于给 3B-2 补了一条它自己当时没有的回归线）
- 登记 **10 条偏离与怪癖**（#186–#195）：`e.name.length > existE.name` 的**数字 > 字符串恒假**
  （#186，照抄死分支）、普通对象字面量的**原型链 12 键** vs Java `Map`（#187，方向是
  **Java 更宽松**，刻意不模拟）、`confidence` 的 **NaN → `null`**（#188，⇒ 比对必须走
  `Json.stringify`）、**两套关系去重键序**（#189）、`allowHasChild` 必须写 `!(length > 0)`
  才能把 NaN 归到放行侧（#190）、`_repairMojibakeNames` ① 的 `split('>')` **不做**
  `filter(Boolean)`（#191）、`pathRe` 的**尾先行断言**（#192）、围栏正则 `\s*` 用窄集的
  **等价性**（#193）、`attachOrphansFromPaths` 的 `entity != rootEntity` 是**死守卫**（#194）、
  `dropRedundantAncestorEdges` 的 `nodeByName` **首个/末个不可分辨**（#195）
- ⚠ **本轮最有价值的产出：28 处「预期 RED 却 GREEN」（v1 21 + v2 7）**，逐个查证后
  **没有一处是「变异太弱」**：**(a) golden 空测 20 处**（v1 的 15 + v2 的 `E1c` / `X1` / `X3` /
  `X5` / `X6`）——menu 只有 72 字符 ⇒ 120 的截断没发生；`'>账户'` 切完只剩 1 段被 `>= 2` 兜住；
  置信度**没有并列**的对；宽分隔符用的是本来就显式列出的 `｜` / `．`；候选评分 0 vs 3 **不并列**；
  乱码阶梯第 2 级就唯一命中；最深路径放在**末行无尾换行**⇒ 被先行断言挡掉；30 字的段超出
  `{1,20}` ⇒ 整条路径不匹配；doc base 只有 1–2 字符被更早的门槛挡住；11 段塞进一个单元格超出
  `{1,7}`；`bestParent` 恰好还是既有父级；文件名包含门槛 / 深度②前缀段数 / `maxDepth` 门槛
  三处同因；v2 那 5 处是「顶级段门禁、`relKeys` 去重、同名实体的 `menus` 覆盖序、规则 0 的门禁、
  模糊基名门槛」压根没有对应用例；
  **(b) J 段两例把 Node 的模糊匹配方向写反了**（Node 是 `parentName.indexOf(n) === 0`，
  即「**实体名是路径段的前缀**」，原用例的 `fuzzy` 恒为空集）；
  **(c) 4 处变异自身的设计缺陷**（门槛是**成对**的两处只改一处 ⇒ 等价；tie-break 方向写反 ⇒
  等于没改；只改了 `source` 那一行；`E1c` 的 `replace(old, new, 1)` 只作用于首处）；
  **(d) 2 处经证明是可证明等价**（`X2` 是**死守卫** ⇒ #194、`X4` 的 `nodeByName` **只按键读值**
  ⇒ #195，不计入缺陷）。修完 (a)(b) 后 golden 234 → **249** 例，v2 再补 5 例 ⇒ **254** 例。
  这是**第五次**撞上「跑绿先怀疑夹具」
- ⚠ **两条基础设施纪律**（本轮实测踩出来的）：①**一次只能有一个变异进程**——首轮 v2 与
  上一轮被中断的 v1 **同时在跑**，两个进程交替改写同一个 `GraphExtractor.java`、共用同一个
  `target/` ⇒ 产出 4 处**假结果**（3 处假 GREEN、1 处假 RED），判据是日志里出现 **NUL 空洞**
  （两个 writer 的 offset 不同 ⇒ 文件被打成稀疏）；重跑改成**在 `/tmp` 的一次性副本里跑**，
  主仓库工作树一行都不动。②**「BUILD SUCCESS」不足以判定 GREEN**——另解析 surefire 的
  `Tests run: N` 并要求 `N >= 50`，堵住「`-Dtest` 没匹配上 / 测试没编译」这条假绿路径
- **83 处反向验证 = 71 处已实测每处都红 + 12 处经证明是等价变异**（`E1a` / `E1b` / `E4` /
  `G4b` / `X2` / `X4` / `EQ1`–`EQ6`），每处都逐条给出判据；按面分组的明细表见
  `docs/03-parity-testing.md` §3.22

**Phase 3 批次 3D-2b（已交付，0 个端点）**

3D-2a 剩下的 **7 个出网方法**全量移植：`_callLLM` / `_extractBatch` / `_runExtraction` /
`extractFromContent` / `extractFromDocsResumable` / `_repairOrphansAndGaps` /
`_discoverCrossChunkRelations`。至此 `tools/graph-extractor.js`（1829 行 / 30 个方法）的
**30 个方法全部落地**，`GraphExtractor.java` 2361 → **3715 行**。这批同样**不新增端点**：
唯一调用方 `POST /extract` 归 3D-3。

- 新增主代码两处：`core/extract/GraphExtractor.java` **+1354 行**（7 个出网方法 +
  `clampConcurrency` / `sleep` / `nowIso` 三个可注入接缝）+ **新类**
  `core/extract/RoutedExtractorLlm.java`（**237 行**，把抽取通道接到 3A 的 `RoutedLlmClient`
  上，含 `ChatOptions` 的 `temperature` / `topP` 透传）。core 主类数 102 → **103**、
  主代码 53739 → **55330 行**
- **零新增依赖**：出网走 3A 已收口的 `LlmClient` 抽象；`Sleeper` / `Clock` / `Executor`
  三个构造参数接缝让对拍**零真网络、零真睡眠**（退避间隔只被记录，不真等）⇒ 宿主无需注册任何 SPI
- **验收口径**：按 Phase 3 规划走「录制 LLM 响应 + fixture 回放」，落地形态是**假 `_callLLM`
  的脚本化回放**——golden 每例存一份 `script`（Node 侧按调用序逐条 pop 的应答串），Java 侧
  `GraphExtractorNetwork.RecordingOffline` 是**同一份脚本的解释器** ⇒ 两侧喂的是同一串字节，
  不存在「录制环境漂移」。脚本项还支持 `{error}`（抛异常）与 `{undefined:true}`（回 `undefined`）
  两种非字符串应答
- **K–R 八段共 127 例**（`llmCall` 18 / `batch` 9 / `pipeline` 12 / `content` 4 /
  `resumable` 19 / `crossChunk` 16 / `repair` 24 / `concurrency` 25），每例按需记
  **六个断言面**：`calls`（调用序 + 每次的 prompt / `ChatOptions`）、`https`（真实出网路径的
  请求形状）、`offline`（离线通道的信封）、`sleeps`（退避间隔序列）、`throws`（抛出点与文案）、
  `hooks`（`extractFromDocsResumable` 的 `onDocDone` / `onGleanDone` 回调序）
- ⚠ **并发口径是「不可观测量」，改用机械抽取表达式对拍**：worker 池宽度在 K–Q 七段的**任何**
  断言面上都不可见（两侧调用序都是 doc 下标序、产物也相同，且 Java 对拍注入的是**单线程 FIFO
  executor**）⇒「`Number(x) || 3` 的 0 分支」与「上限 `8 → 4`」两处变异**双双跑绿**。解法与
  `parity/tables.js` 机械抽取 SheetJS SSF 内建表同法：从 `tools/graph-extractor.js` 原文里
  **正则抽出那一行表达式**再 `new Function` eval，记下真正起到的 worker 数（`ceil` 之后的整数）。
  golden 顶层新增 `concurrencyExpr` / `gleaningExpr` 两个**纯字符串**（不是 `compact()` 过的
  JSON ⇒ Java 侧必须用 `GraphExtractorGolden.compact(key)` 读），`assertExtractedExpressions()`
  守门：Node 改了那两行、或 Java 转录漂了都会红
- 对拍语料：`parity/dump-graphextractor.js` 1411 → **2772 行**；`graphextractor-golden.json`
  259KB / 1740 行 / 254 例 → **742KB / 2705 行 / 381 例**（十八段 A–R，md5
  `bf06ef1d5511716cb34147816c63584a`），已实测连跑两遍逐字节相同。**A–J 十段的 254 例逐字未变**，
  只有 3 例因反向验证需要被改写（`content.rawEntityCountFeedsEntitiesExtracted` /
  `resumable.gleanCheckpointReusedWithoutLlm` /
  `repair.noHasChildInSchemaFallsBackToCategoryDomain`）。`parity/*.js` 仍 25 个。
  测试数 1371 → **1397**（core 1065→**1091** / server 306→**306**），类数 136 → **144**
- 登记 **3 条偏离**（#196–#198，全是**可证明等价变异**，判据逐条写在
  `docs/04-integration-guide.md`）：gleaning 合并时已有边那侧 `jsStr(...)` ≡ `orEmpty(...)`、
  `_discoverCrossChunkRelations` 的 `r.source !== r.target` 是**死守卫**（上游两条解析路径都已
  过滤自环）、`parentNorms` 的首见优先 vs 末个覆盖**不可分辨**
- **72 处反向验证 = 69 RED + 3 等价**（`M4` / `P7` / `Q12`）：L1–L6 / M1–M8 / N1–N4 / O1–O11 /
  P1–P10 / Q1–Q19 共 58 处打 `GraphExtractor.java`，K1–K14 共 14 处打 `RoutedExtractorLlm.java`。
  首轮 51 RED + 21 GREEN，补完夹具后复验 18 RED + 3 GREEN，剩下 3 处全部经证明是等价变异 ⇒
  **零真实盲区**；按面分组的明细见 `docs/03-parity-testing.md` §3.22
- ⚠ **21 处「预期 RED 却 GREEN」无一例是主代码写错**：14 处是 golden 缺用例（补 14 个新例）、
  3 处是既有空测（`N1` 两个数恰好都是 2 / `O9` 首抽 3 实体压根不进 glean 支路 / `Q11` 用例名说
  回落 DOMAIN 但夹具只有 CATEGORY）、2 处是并发不可观测（⇒ 新增 R 段 25 例）、1 处是 Java 夹具
  **根本不记 `topP`**（`K10`：`RecordingOffline` 只在非 null 时追加该键，缺省不记 ⇒ 既有 golden
  字节不变）、1 处（`M8`）需要**靠 `sourceDoc` 拼接序**才暴露。这是**第六次**撞上
  「跑绿先怀疑夹具」
- ⚠ **四条夹具陷阱 + 一条基础设施纪律**：① `pathRe` 的尾先行断言 `(?=[\n,])` ⇒ **末行无尾换行
  的路径压根不匹配**（#192 的复发），`csvOf` 不自动补尾换行；② 给顶级段单独一行 CSV 会让它拿到
  **单段 menu**，从而**毁掉** `_dropRedundantAncestorEdges` 的规则 0（门禁是
  `!tMenu && !topSegs[t]`）；③ `_detectAndResolveConflicts` 按归一名分组只留置信度最高者 ⇒
  **会掩盖消解顺序的差异**，必须让副本带**不同的 `sourceDoc`** 靠 `_mergeEntity` 的来源拼接暴露；
  ④ 并发不可观测（见上）。纪律：`cp -a` **保留 mtime** ⇒ 还原源文件后 Maven 认为 class 更新而
  不重编、**陈旧变异体会假装 RED**，还原后必须 `touch` 或 `clean`

**Phase 3 批次 3D-3（已交付，1 个端点 —— `/api/org-graph/*` 的无条件 501 归零）**

`POST /api/org-graph/extract` 从无条件 501 变成真实现（`routes/org-graph.js:2911-3069`，
159 行的路由本体）。这是 Phase 3 的**里程碑**：`/api/org-graph/*` 的 51 个端点**全部落地**，
无条件 501 出口 1 → **0**，条件性 501 早已归零 ⇒ **网关可以把整个 `/api/org-graph/` 前缀
一次性切到 Java 版**，不再需要按路径灰度分流。

- 落地的编排（`server/service/ExtractService.extract`，**631 行**）：**三条通道，次序即契约**
  ①**ID 直连**（`detectIdTreeColumns` + `buildDocumentFromIdTree`，`mode:'id-tree'`）→
  ②**路径前缀降级**（`detectPathTreeColumns` + `buildDocumentFromPathTree`，`mode:'path-tree'`）→
  ③**LLM 分块抽取**（`chunkContent(4000,400,maxChunks,isTabular)` → `extractFromDocsResumable`）。
  前两条**零 LLM**，于是「未配模型」只在第三条才 503 —— `getLLMRoute()` 在前两条命中时
  **一次都不调**（golden 记 `routeCalls:0`）
- **新增 SPI `ExtractEngineFactory`**（`server/spi/`）+ 默认实现 `GraphExtractorEngineFactory`
  （`server/adapter/`）+ 一个 `@Bean @ConditionalOnMissingBean`。为什么需要它：
  `GraphExtractor` 是 `final` 的（30 个方法全部由 `graphextractor-golden.json` 的 381 例逐字钉住）
  ⇒ **无法子类化**，而路由面的对拍必须在「整个 GraphExtractor」这一层打桩
  （Node 侧生成器就是把 `tools/graph-extractor.js` 在 `require.cache` 里整体换掉的）。
  若只在 `_callLLM` 那层打桩，路由面的用例会被内核行为污染，两批语料的边界就糊了。
  宿主若要接平台侧统一的抽取网关，声明同类型 Bean 即整体替换
  （与 `DocumentTextExtractor` / `SshTunnelTransport` 同一个套路）
- **两条通道返回不同的 `data` 键序**：零模型通道是
  `document, stats, mode, sourceModel, validation, entities, relations, resume`
  （`entities` / `relations` 恒为空数组，只为兼容旧 `ExtractResult` 消费方）；
  LLM 通道是 `entities, relations, stats, resume`，**没有 `document`**
- **四处反直觉口径**（golden 逐条钉住）：①**摘要键 ≠ 缓存目录**——`buildExtractDigest(asset,…)`
  用请求里的**原始 asset 值**（缺省是空串），`readExtractCheckpoint(a,…)` / `pruneExtractCache(a)`
  用**解析后的资产目录**，于是「不带 asset」的请求摘要键是 `sha1(''|…)`、文件却落在
  注册表第一个资产的目录下（⇒ `cacheAfter` 快照**必须遍历全部资产**）；②`gleaning !== false`
  是**严格比较**，只有字面量 `false` 关掉二次扫描，`0` / `''` / `null` / `'false'` 全算开启；
  ③`isTabular` 的正则必须写 **`\.…\z`** 而不是 `$`（Java 的 `$` 还认「末尾换行之前」，
  JS 非 multiline 的 `$` 只认串尾 ⇒ `'a.csv\n'` 在 Node 里**不是**表格，#174 同类）；
  ④`pruneExtractCache` 的调用位置在全失败 502 判定**之后**（502 时不清缓存）
- **零新增依赖**：出网走 3A 已收口的 `HttpTransport`（`RoutedExtractorLlm` 的公网 /
  内网 ccbNewClient 双通道），`MODEL_MODE=offline` 时抽取链路自动切到信封协议；
  装配时 `modelEnv(properties)` 是 `GraphBuilderServerConfiguration` 的 `private static`，
  这也正是**必须走 `@Bean`** 而不能在 `@Service` 里自造的原因
- 顺带把 `GraphExtractor.ResumableOptions` 的 7 个访问器转 `public` 并加了一个只读的
  `snapshot()`：它随 SPI 一起暴露给宿主，包级访问器够不到（`GraphExtractor.java` 3715 → **3746 行**）。
  另把 `AssetStore.writeStagedSourceModel` 的返回类型 `void` → `ObjectNode`
  （Node 的 `stageSourceModel` 也 `return normalized`，路由要读它的
  `schema` / `canonicalDigest` / `origin` / `rows.length` / `headers.length`）
- 对拍设施：`parity/dump-extract.js` 725 → **1351 行**（新增 F 段）→
  `extract-routes-golden.json` 四段 → **162 例**（C `cache` 36 / D `progress` 18 /
  E `routes` 12 / **F `extract` 96**），**730KB / 3142 行**，md5
  `dc6722ae7a2ebbc47082c626fd9a6cf0`，已实测连跑两遍逐字节相同；
  **core 子集 md5 一字未动**（`bbce06ee2ad5074edb644317013fb054`，A/B 两段 81 例）——
  F 段跑在**独立沙箱** `<workDir>/f/` 里，与 A–E 段完全隔离。
  F 段的桩打在 `require.cache`（`tools/graph-extractor.js` + `tools/llm-client.js`），
  **必须在 require 路由副本之前装好**（路由 require 时就解构了）；
  每例记 **11 个断言面**：`status` / `envelopeKeys` / `payload`（逐字）/ `isoCount` /
  `dataKeys` / `routeCalls` / `ctor` / `invocations` / `cacheAfter` / `progressAfter` / `logs`
- Java 侧新增 `server/service/ExtractEndpointTest`（1 个方法跑完 96 例，与
  `ExtractProgressEndpointTest` 的 12 场景同一套写法）+ `ExtractRoutes` 593 → **1113 行**
  （F 段的摆盘算子 `rmCache` / `mkdirCache` / `seedCache`、两份桩、`scrubIsoAny` 按**值形状**擦
  ISO 并计数、`cacheSnapshot` 遍历全部资产）。测试数 1397 → **1398**，类数 144 → **145**
- ⚠ **本轮踩到的两条夹具纪律**：①golden 的 `extractTemplateSentinel` 是
  `compact(TEMPLATE_SENTINEL)`——比 `extractTemplates` **多包一层引号**，直接 `.asText()`
  拿到的是带引号的 14 字符，于是「哨兵 → 真 v4 模板」的替换静默失效、模板文件被写成
  12 字节的哨兵串；②Node 侧 `require` 路由模块时就跑 `migrateRegistryAssetTemplates()`，
  给缺 `starter_graph` 的私有模板**补空图并回写磁盘**（幂等）⇒ 夹具必须按「先铺模板、
  后跑迁移」的顺序调 `AssetRegistryStore.migrateAssetTemplates()`，否则模板校验会多出一条
  `STARTER_GRAPH_INVALID`
- **30 处反向验证 = 27 处已实测每处都红 + 3 处 GREEN**（`M5` / `M16` / `M23`）。
  首轮 23 RED + 7 GREEN，其中 **4 处是 golden 缺用例**，补 5 例后转红：
  `overlap=400` 只在「段落装不下 ⇒ 带上一块尾巴 `slice(-overlap)`」那一支才进块长
  （旧的 BIG 语料走句子边界 ⇒ `step=bestCut`，压根不回退 overlap）、
  `isTabular` 传给分块器这件事要靠**同一份硬切内容 + 只差文件名后缀**的一对用例才照得到
  （行尾 `\n` 在 2999、句号 `。` 在 3500，`preferLineBreaks` 取 3000 / 否则取 3501）、
  `'a.csv\n'` 的 `$` vs `\z`、`jobId:0` 的假值回落。剩 3 处：
  **2 处经证明等价**（`M5` 的 `Number(x) || 10` 假值回落被 `Math.max(…,10)` 完全覆盖；
  `M16` 的两条通道次序——`detectPathTreeColumns` 见到父列**一律返回 null**、
  `detectIdTreeColumns` **要求**父列 ⇒ 两个检测器互斥，换序不可能改变结果）、
  **1 处不可观测**（`M23` 的 `SourceModel 暂存失败` 日志文案：没有用例能让 `stageSourceModel`
  抛异常，从路由侧也造不出来）。这是**第七次**撞上「跑绿先怀疑夹具」

**Phase 3 批次 3E-1（已交付，0 个新端点 —— 全工程无条件 501 归零）**

`routes/graph-builder-tools.js`（294 行）**全量移植**：`POST /api/graph-builder/tools/node-review`
从无条件 501 变成真实现。它**不在 `/api/org-graph/*` 前缀里** ⇒ 端点计数仍是 **51**、
本批 **0 个新端点**，但这是**全工程最后一条无条件 501**（`NotPorted.raise` 在 main 只剩
`server/service/DocumentParseService.java:102` 一处**条件性**用法，宿主排除 POI/PDFBox 时才触发）。

- `core/review/NodeReview.java`（**510 行**，逻辑主体）+ `core/review/NodeReviewText.java`
  （**190 行**，**机器生成**的文案常量层，不要手改）+ `server/service/NodeReviewService.java`
  （**216 行**）+ `server/web/GraphBuilderToolsController.java`（**66 行**，桩换真实现）。
  主代码 156 → **159** 个文件 / 56058 → **57016** 行；`@Bean` 装配总数仍 **19**
  （`NodeReviewService` 是 `@Service`、控制器是 `@RestController`，都走组件扫描）；**零新增依赖**
- **专有外壳**：成功 `{items,generatedAt}`、失败**裸** `{"error":"一句话"}`（`error` 是**字符串**、
  **没有 `code`**，也不套 `{success,data}`）⇒ 网关与前端**只能按 HTTP 状态码分支**，
  `jq '.error.code'` 恒为 `null`。`Content-Type` 逐字是 `application/json; charset=utf-8`
  （**分号后带空格**，#207——`MediaType.valueOf(...).toString()` 会把空格规范化掉，
  所以控制器存**字面量** header）
- **控制器自己按 UTF-8 读字节**（收 `HttpServletRequest`）：Node 无条件 UTF-8，而 Spring 的
  `@RequestBody` 会跟请求头 charset。⚠ `NodeReviewService` 有**两个构造器** ⇒ 生产那个必须标
  `@Autowired`，否则 Spring 报 `No default constructor found`
- **四道门禁，次序即契约**：请求体解析失败（400 `请求体解析失败：X`）→ `element.id` 空白
  （400 `element.id 必填`）→ `fieldLines` 为空（**一次模型都不调**、直接 200 空 items）→
  LLM 未配置（**502** `AI 审核服务调用失败：未配置 LLM API Key`，⚠ **不是 503**，
  与 `/fill-gaps`、`/generate` 不同族）。这个端点**一个 `ErrorCodes` 常量都没有**、
  也没有 500 兜底（外层 catch 折成 502 `未知错误`）。⚠ 空体 `''` 走 `element.id 必填`、
  **纯空白体 `'   '` 走解析失败**（两个不同分支，别在网关侧抹平）
- **两处 `===` 严格比较照抄**：`kind === 'edge'` 出现 **3 次**（prompt 标题 / 审核要求分支 /
  `templateFieldSpec`）、`t.type === elementType` **1 次** ⇒ 大写 `EDGE` **不匹配**、退回节点文案；
  模板 `type` 写成数字时严格比较**永不匹配**、只能靠 `types.length === 1` 的兜底
- **审核 ID 种子**：`nr-` + `sha1(payload)` 的 `slice(0,12)`（payload **键序**、整数样式键的
  **规范化位置**、对象值的 `JSON.stringify` 折法全被 golden 钉住）；`maxTokens` 固定 **12000**
- 对拍设施：新增 `parity/dump-nodereview.js`（**577 行**，三段 A–C）→ **两份** golden：
  `nodereview-golden.json`（A 段 `fieldLines` **29 例**，4.2KB / 153 行，
  md5 `f072c9f7a8bc779cacee6ccaf0a36975`）与 `nodereview-routes-golden.json`
  （B 段 `templateSpec` **27** + C 段 `routes` **75** = **102 例**，280KB / 832 行，
  md5 `b0c256cebca9f44c9fa155fc61b2f08e`；状态码分布 **200×57 / 400×10 / 404×2 / 502×6**）。
  C 段每例比 **5 个断言面**——status / contentType / bodyKeys / body 逐字 /
  `llmCalls[{system,opts,prompt}]`（`StubLlm` **纯回放**、不重算）；顶层另守
  `llmCallCount == 60`（**模型调用总量**）、`registry`、**6 份** `templates`、`llmSystems`、
  `llmOpts`、`fixedNow`。已实测换 `--work-dir` 双跑逐字节相同。**第三个 Python 提取脚本**
  `parity/emit-nodereview-text.py`（**290 行**）**生成整个 `NodeReviewText.java`**。
  ⚠ **Javadoc 里绝不能出现 `*/`**——Node 剥围栏正则的尾巴是 `\s*/gi`，照抄进注释块会
  **提前闭合**、编译报一串「class, interface, enum, or record expected」⇒ 生成器把正则
  **写成散文**。复算方式见 `docs/03-parity-testing.md` §3.23
- **六份资产夹具**：`asset-a` 富模板 / `asset-b` **无 template.json** / `asset-c` **模板损坏 `{oops`** /
  `asset-d` 单类型零字段 / `asset-e` 单类型无 label + `edge_types:[]` / **`asset-f` `type` 写成数字**
  （把「`===` 严格比较永不匹配」与「`types.length===1` 兜底与类型无关」分开钉）。
  每份都带 `starter_graph` ⇒ Node 的 `migrateRegistryAssetTemplates()` 幂等空转、不回写 ⇒
  **Java 侧不必复刻迁移**（与 3D-3 段 F 的纪律**相反**）
- **三处擦除/哨兵 + 一处不擦**：`请求体解析失败：<parse-error>`（V8 vs Jackson 文案不同）、
  `{name: undefined}` → `{"name":"__undef__"}`（`JSON.stringify` **丢掉 undefined 的键**而
  `Object.keys` 不丢 ⇒ 第一版 golden 让 Java 返 `""`、Node 返 `- name：（空）`）、
  `template` → `"null"` / `{"__corrupt":true}`；`generatedAt` **不擦**——Node 把 `global.Date`
  钉成 `2026-01-02T03:04:05.678Z`、Java 注入同一个 `Clock.fixed` ⇒ 逐字可比
  （比 `/generate` 的 `<iso>` 擦除法严一档）
- ⚠ **有一条 golden 表达不出来**：JS 对象把「数组索引样式」的键规范化到最前且数值升序 ⇒
  字面量 `{z:'1',2:'b',a:'3',1:'a'}` 在 V8 里插入序**已经是** `1,2,z,a`，生成器带不出「敌意插入序」；
  Jackson 的 `ObjectNode` 用 `LinkedHashMap` 原样保留 ⇒ 由
  `NodeReviewFieldLinesTest.integerLikeKeysAreCanonicalizedRegardlessOfInsertionOrder` 手工钉
- **57 处反向验证 = 54 处已实测每处都红 + 3 处 GREEN**（#208 不可观测 + #209/#210 可证明等价）。
  另有 **3 条刻意偏离** #205–#207（判据见 `docs/03-parity-testing.md` §7.20）：
  **#205** Node 的 `handleGraphBuilderToolsRequest`（`routes/graph-builder-tools.js:287`）
  **既不 await 也不 catch** ⇒ `reviews` 里的 `null` 条目会让 TypeError 变成未处理 rejected promise、
  `res.end()` 永不调用、**客户端挂起**，Java 刻意宽松（跳过 / 200 + 空 items），
  golden **刻意不覆盖**（会让生成器挂死）；**#206** 模板 `node_types` 是「真值但非数组」⇒
  Node `types.find is not a function` 被外层 catch 接成 **404**（泄露 V8 文案），
  Java 折成**空串**、审核继续 200。**第八次**撞上「跑绿先怀疑夹具」：M22c（`templateFieldSpec`
  的 `edge` 放宽成 `equalsIgnoreCase`）首轮**绿** ⇒ 先查夹具 ⇒ B 段没有「大写 `EDGE` + 带
  `assetId`」的组合、C 段的 `kindUppercaseEdgeIsNotEdge` **没给 `assetId`**、压根不进模板通道 ⇒
  补 `kindUppercaseEdgeReadsNodeTypes` 后**转红**
- 测试数 1398 → **1412**（core 1091 → **1094** / server 307 → **318**），类数 145 → **147**

**Phase 3 批次 3E-2（已交付，1 个新端点 ⇒ Phase 3 全部收尾）**

`handleAuditStream`（`routes/org-graph.js:2367`，分发正则在 `:2435`）**全量移植**。
⚠ **台账 #297 起路径已迁移**：从 `POST /api/org-graph/builder-agent/v1/sessions/:id/audit-stream`
改成 **`POST /api/org-graph/audit-stream`**——对话建图（`/auto-build`、`builder-agent/**` 透传、
`BuilderAgentChat`、AI 抽屉的补全/对话页签）已整体移除，SSE 语义审核作为唯一保留的衍生能力
从 `builder-agent` 前缀下摘出；Node 侧仍留在原路径（刻意偏离），golden 的 6 例 503 代理与
2 例 session-id 场景随之删除（49 → **41 例**、LLM 调用 71 → **69**）。`/api/org-graph/` 下归 Java 的
组合仍是 **52** 个（51 个 `org-graph` 端点 + 这一个）。

- `server/service/AuditStreamService.java`（**359 行**）+ `server/web/AuditStreamController.java`
  （**135 行**，**第三个控制器**）+ `BodyLimitFilter` 一条放行例外 + `core/quality/GraphAudit.java`
  新增 `iterableOf`（修 #211，1219 → **1253** 行）。主代码 159 → **161** 个文件 /
  57016 → **57561** 行；`@Bean` 装配总数仍 **19**（`@Service` + `@RestController` 走组件扫描）；
  **零新增依赖**
- **第五种响应形状：SSE 帧流**。`text/event-stream; charset=utf-8`（⚠ **带空格**）+
  `cache-control: no-cache` + `connection: keep-alive`，每帧 `data: ` + `JSON.stringify(event)` + 空行
  ⇒ 控制器返回 **`void`**、直写 `getOutputStream()`；帧字节必须走 `Json.stringify`
  而不是 `Json.write`（后者会把 `1.0` 写成 `1.0`，而 `JSON.stringify` 只写 `1`）
- **HTTP 状态码恒 200**：响应头在校验之前就发出去了 ⇒ 失败**只能靠事件表达**，
  `ErrorCodes` 一个都不用、也没有 `{success,data}` 外壳。四类失败是**零帧 / 半截断流**而不是
  error 事件（资产不存在、`asset` 不是字符串、模板缺失、模板损坏 ⇒ **零帧空 body**；
  大图悬挂边 ⇒ 两帧后断流；`edges` 真值非数组 ⇒ 一帧后断流）
- **与 `/audit` 的五条外壳差异**：① 帧流 vs `{success,data}`；② 缺 `document` 是
  200 + `{"type":"error","message":"缺少图谱文档"}` vs 400 `ORG_GRAPH_AUDIT_DOC_REQUIRED`；
  ③ 资产不存在是 200 + 零帧 vs 404；④ **不读查询参数**（`?asset=` 被忽略，
  `/audit` 是 `body.asset || queryAsset`）；⑤ 请求体上限 **64MB** vs 1MB
- **两条 `warning` 的位置是相反的**（照抄 Node，别在网关侧归一）：模型抛错 ⇒
  `progress → warning → merged → done`（**没有** `findings` 帧）；模型输出解析不出来 ⇒
  `progress → findings → merged → warning → done`
- **两道「有没有这一帧」的门禁**：`deterministic.length` 决定大图有没有 `findings(batch 0)`；
  `r.ok && r.findings.length` 决定空批推不推帧（`ok` 是冗余项，#214，**照抄保留**）。
  `done.summary` 六键序 `nodes,edges,deterministic,semantic,batches,coverage`，
  `coverage` 是 `full`（小图）/ `batched`（大图）
- **请求体自己读、自己限 64MB**：Node 是 `parseBody(req, 64*1024*1024).catch(()=>({}))` ⇒
  超限 / IOException / 0 字节 / 解析失败**一律折成空对象**（**413 也吞掉**），
  于是全部表现为那一帧 `error`。⚠ `BodyLimitFilter` 必须**放行**这条路径，
  否则超限会变成 413 + 标准壳（Node 那边是 200 + error 事件）
- ~~`sessionId` 只是正则里的 `[^/]+` 占位、**不进任何逻辑**~~ —— 台账 **#297** 起新路径
  `/api/org-graph/audit-stream` **没有 session 段**，那 2 例已从 golden 删除
- 对拍设施：新增 `parity/dump-auditstream.js`（**470 行**）→ **一份** golden
  `auditstream-golden.json`（交付时 `streams` 段 **49 例** / 372KB / 381380 字节 / 1009 行 /
  md5 `55c3ad616a237eb863c9db552f1b5d5b` / **71 次** LLM 调用；**台账 #297 删掉 8 例后为
  41 例 / 356236 字节 / 871 行 / md5 `6a6e5e68f79f90dacc5aeebec93bd5ab` / 69 次**）。跑一次 **60–100s**
  （退避是**真 sleep**：本批要拍的正是「退避期间其余批次先跑完」这个次序效应），
  已实测**换 `--work-dir` 双跑逐字节相同**。**内核不重拍**——确定性规则 / 内容索引 / prompt /
  分治编排已由 `docs/03-parity-testing.md` §3.17 的 247+24 例钉住，这批只钉
  「同一套内核 → **SSE 事件序列**」这层外壳，所以 golden 只有 server 一份
- 每例比 **6 个断言面**——`handled`（分发正则是否命中）/ `status` / `headers` 逐字 /
  `frames` **原文逐字**（含 `data: ` 前缀与空行帧尾）/ `eventTypes` / `ended`，
  顶层另守 `llmCallCount == 69`（交付时 71）、`sseHeaders`、`streamPath`、`auditLimits` 13 个常量。
  ⚠ **回放主键是 `promptSha1` 而不是 `promptRecord`**：`tree(40,26)` 切 4 批时第 2、3 批的
  行数与「头 20 / 尾 5」行**逐字相同**（差异全在中间的节点清单里），按 `promptRecord`
  建索引会把两批的回复**串台、而且串台之后仍跑绿**
- ⚠ **帧序两级比对**（#216）：先按原序逐字比；不过则要求 golden 的这一例**确有重试**
  （同一 `promptSha1` 出现 ≥2 次，从数据算出来、不写死用例名），再把「已完成 N/M 批」计数帧
  从两侧同时摘出来分别按原序比。判据：**生产里这个次序本来就不确定**（取决于各批模型时延），
  钉死它等于钉一个计时假象；41 例里只有 `partitionedBatchTwoFails` 走第二级
- **35 处反向验证 = 33 处已实测每处都红 + 2 处 GREEN**（#213 既有分叉，**已于遗留收口轮修掉** +
  #214 可证明等价）。
  **#211 是一条真实缺陷（已修）**：`deterministicAudit` 把「真值非数组」的 `nodes`/`edges`
  折成空表，而 Node 是**崩的**（`/audit` 500、`audit-stream` 断流），Java 却返回
  **200 + 一份看起来正常的审查结果**。这类「把崩溃折成成功」的分叉在 golden 对拍里**天然隐形**
  ——两侧都跑绿的用例压根不会去传畸形输入，只有当**另一个端点**把畸形输入带进同一个内核时
  才暴露（推论：**共用内核每多一个调用方，就该重跑一遍「畸形输入」这一维**）。
  **第九次**撞上「跑绿先怀疑夹具」（累计 59 → **61** 处）：「非字符串 `asset` 折成字符串」
  在夹具里没有 id 为 `"12"` 的资产时必然 GREEN（折了也查不到 ⇒ 同样零帧）⇒
  先在注册表**末尾**补一个带可用模板的 `"12"`（排末尾是因为两侧 `defaultAssetId()` 都取第一条），
  该变异**转红**
- 测试数 1412 → **1438**（core 1094 → **1095** / server 318 → **343**），类数 147 → **149**

**Phase 3 全部收尾（批次 3E-2 已交付）**

- `/api/org-graph/` 下归 Java 的组合 **49 个**（48 个 `org-graph` 端点 + `audit-stream`），
  **全工程无条件 501 归零**。`NotPorted.raise` 已随 **台账 #298** 删除（main 长期无调用方），
  只剩 `NotPorted.capability` 在 `server/service/DocumentParseService.java:102` 的一处**条件性**用法
  （宿主排除 POI / PDFBox 时才触发，⚠ **不要拿它做灰度回退**）
- ⚠ **台账 #297：对话建图整体移除**。`/auto-build` 页面、`BuilderAgentChat`、`AiAssistDrawer` 的
  「AI 补全 / AI 对话」两个页签、`api/orgGraph.ts` 的 6 个 `builder-agent` 函数都已删除；
  后端 `builder-agent.url` / `BUILDER_AGENT_URL` 一并作废。**唯一保留的衍生能力是本地 SSE 语义审核**，
  路径从 `…/builder-agent/v1/sessions/:id/audit-stream` 改为 **`POST /api/org-graph/audit-stream`**。
  ⇒ 网关**不再给 `builder-agent/` 前缀写 `location`**（`docs/02-api-contract.md` §6 的 D2 组撤销）；
  Java 侧该前缀落 `/**` 兜底 ⇒ **404** `ORG_GRAPH_ROUTE_NOT_FOUND`（Node 是 503，
  台账 #212 的偏离在本轮从「裂成两半」变成「整体不归 Java」）
- **仍留一条已知缺口（不是端点，不影响 501 归零）**：`OrgGraphService.createPublishRequest`
  在源模型摘要不匹配时**不做 backfill**（`SourceModel.fromGraphDocument` 早在批次 2B-2 就绪，
  只差接线；Node 侧也只在 `/reviews/apply` 与 `resolveQualityContext` 用它）。
  见 `docs/01-module-mapping.md` §6
- 各子批的交付明细：3A 离线模型通道 → 3B-1 `/fill-gaps` + `/resolve-entities` → 3B-2 `/audit`
  → 3C-1 `/eval-dataset` → 3C-2 `/generate` → 3D-1a 抽取地基 + `/extract-progress`
  → 3D-1b 源模型表格 / 路径导入 → 3D-2a/2b `GraphExtractor` 30 个方法 → 3D-3 `/extract`
  → 3E-1 `tools/node-review` → **3E-2 `audit-stream`**（逐批小节见上，规划见
  `docs/00-migration-plan.md` §3）。原先把「向量库 + embedding + 场景文本导出」也归到 Phase 3
  是**判断错误**：它们是 `POST /deploy-graph` 的硬依赖，已归位到批次 2C-2

**遗留收口（Phase 3 之后，已交付，0 个端点）**

Phase 3 收尾后跑了一轮遗留清单，把此前几批**登记在案但刻意没修**的问题一并收口。
**不新增端点、不改任何响应形状**（除了一条**条件性** 501 的 message 文案），
全量 `mvn -B -o test` **BUILD SUCCESS**：**149 类 / 1440 例**（core 109/1097 + server 40/343）。

- **#213 收口**（曾是已知分叉里**唯一一条「调用方拿到别的资产的结果」**的条目）：
  `AssetRegistryStore.resolve` 去掉两处 `trim` ⇒ 只有 `null` / `''` 回落默认资产，其余**原样**进
  注册表严格查找，404 文案也保留原样空白（与 Node 的 `'图谱资产不存在：' + assetId` 逐字相同）。
  与 Phase 1.5 的 `/assets/{id}/**`「全线改用严格解析」是同一口径的延伸。
  特征测试 `blankAssetStringDivergesFromNode` → **`blankAssetStringIsNotFoundLikeNode`**
  （从「钉住分叉」升级为「钉住对齐」：谁把 trim 加回去这条就红），共享层另加
  `OrgGraphServiceAssetTest.resolveUnknownAssetFails` 的纯空白 404 断言。
  **回归面**：`/deploy-progress` 不走 `resolve`（Node 侧同样直接用原串），其余十几个端点走它 ⇒ 1440 例无回归
- **#217（新登记，已修）：宽空白集有两套实现**。`JsonValues.isJsWhitespace` 旧实现是
  `Character.isWhitespace(c) || isSpaceChar(c) || c == '\ufeff'`，比 ECMA-262 **多算** `U+001C`–`U+001F`
  ⇒ `parseInt("\u001c12", 10)` 在 V8 是 **NaN**、Java 得到 **12**（分页 `limit` 与数字查询参数
  因此走不同分支），`Number(...)` 同理；`trimmed` / `text` 另有一处**反向**分叉（走 `String.trim()`，
  会剥 C0 控制符而 JS 不剥 ⇒ `"\u0001"` 在 Node 是**真值**、Java 判成空白）。
  修法：三处统一到 `JS_TRIM_SPACES` **一张表**，删掉重复的私有 `trimJsWhitespace`
  （`parseNumericLiteral` 改用 `jsTrim`）。看门狗 +2 例（`JsonValuesTest`），期望值先在 Node 上实跑确认
- **#218（新登记，已修）：偶发 flake 的根因是数据竞争，不是断言写松了**。`QualitySemantic.run`
  按规则**并发**（4 线程池），而 `QualitySemanticTest.promptCarriesExplicitIndex` 的 LLM 回调把
  prompt / system 收进 `HashMap` + `ArrayList` ⇒ 并发写偶发丢条目、`hasSize(4)` 时不时红
  （红的时候像「golden 漂了」，很容易误查生成器）。修法：`ConcurrentHashMap` +
  `Collections.synchronizedList`。⚠ **方法论**：被测代码里有线程池，测试的收集容器就必须按
  并发写来选；这类 flake 与 golden 无关，**别用「重跑一次就绿」掩盖**
- **#219（新登记，不改 golden、改成显式标注）**：`parity/dump-golden.js` 扫的是
  `data/graphs/org/custom/` 下的**散装**旧布局文件，而现在资产都住在 per-asset 子目录里
  ⇒ 本机重跑得到 `documents=0 / sourceModels=0`（1311 字节），与已提交的 8493 字节不同。
  **不是生成器坏了、也不是 Node 实现漂了**，是那份 golden 依赖宿主机 `data/` 的历史布局
  ⇒ 归进脚本的 `ENV_DEPENDENT`，默认不参与漂移门禁（`--with-env-dependent` 才校验）。
  推论：**读真实 `data/` 的生成器不适合进 CI 门禁**，要进就得先给它 `--work-dir` 沙箱
- **新增语料漂移门禁 `parity/verify-goldens.sh`（220 行）**：快照 → 重跑全部生成器 →
  逐字节比对 → 还原（`trap … EXIT INT TERM`，异常与 Ctrl-C 也还原）。命令清单**直接从本文件的
  bash 块里抽**（单一事实来源，不另维护 manifest）；26 条命令里 **22 条**参与校验、
  3 条只写 `/tmp`（期望值内联在 Java 测试常量里，自动跳过）、1 条环境相关。
  本机实跑 **22/22 逐字节相同**（含最慢的 `auditstream`：49s 重算，md5 仍是 `55c3ad61…`）。
  ⚠ CI 里按 id 分片（`--only=` / `--exclude=`）：全量约 80 秒
- **条件性 501 的文案**：`NotPorted` 拆成 `raise`（尚未移植，文案含规划批次）与
  **`capability`**（端点已移植、只缺运行期能力）。`DocumentParseService.java:102` 改用后者——
  旧文案写「规划批次：Phase 2 批次 2D-2」，而 2D-2 早已交付，读起来像还没移植。
  **状态码与错误码不变**（501 + `ORG_GRAPH_NOT_PORTED`），只有 message 变
- **离线打包出口**：`spring-boot-maven-plugin` 收进**默认激活**的 `boot-jar` profile ⇒
  `mvn -o -DskipTests -DskipBootJar package` 能在纯离线环境出**普通 jar**（已实测）。
  缺件时**整个 package 阶段**都失败，而 `-Dspring-boot.repackage.skip=true` **救不了**
  （Maven 得先解析插件才读得到参数）；**默认行为（打 fat jar）不变**。
  ⚠ **后续更新**：那七个构件现已全在本地仓库 ⇒ `mvn -B -o -DskipTests package`
  **离线也能出 fat jar**（44 MB / 49 个嵌套 jar，已实测），`-DskipBootJar` 退回成
  「只要普通 jar」时的更快出口
- **台账编号漂移**：4 个 server 源文件的注释把「Java 不实现代理」写成 #211、把 trim 分叉写成
  #212，与 `docs/03-parity-testing.md` §7.21 的权威编号不一致 ⇒ 统一为 **#212 / #213**
  （只改注释与 `@DisplayName`，断言一行没动）。另消掉 `PartitionedAuditTest` 的 non-varargs 编译告警
- **反向验证 3 处，全部 RED**：**A** 把 `resolve` 的 `trim` 加回去（#213 复发）⇒
  `OrgGraphServiceAssetTest.resolveUnknownAssetFails` +
  `AuditStreamEndpointTest.blankAssetStringIsNotFoundLikeNode` 双红（实跑 27 例 / 2 类）；
  **B** / **C** 分别把 `isJsWhitespace`、`trimmed` 退回旧实现（#217 复发）⇒ `JsonValuesTest`
  的两条新看门狗各红一次。⚠ A 条首轮报的是**假 GREEN**：`-Dtest=A+B` 里的 `+`
  **不是 surefire 的分隔符**（必须用逗号），配上 `-Dsurefire.failIfNoSpecifiedTests=false`
  ⇒ 一个测试都没匹配上也照样 BUILD SUCCESS。修法两条：定向跑多类一律 `-Dtest=A,B`；
  RED/GREEN 判定**必须解析 `target/surefire-reports/*.xml`** 实证「预期的类确实跑了且
  `tests > 0`」，否则记 `INVALID`（既不算红也不算绿）。详见 `docs/03-parity-testing.md` §7.22
- 文档：`docs/03-parity-testing.md` 补 §3.25（漂移门禁）+ §7.22（本轮台账），并把上一轮
  **误接在文件末尾**的 §7.21 搬回 §7.20 之后；`docs/04-integration-guide.md` §3 补
  `-pl … -am` 的坑（不带 `-am` 会因解析不到 core 而失败，报错像依赖缺件）

**上游同步轮（Node 侧 4 个 commit，已交付，0 个新端点）**

移植基线是 Node 仓的 `59641ad`；本轮把上游此后新增的 4 个 commit **依次**合进 Java
（`1f32784` → `044e394` → `338b6c6` → `2762ce2`，上游 HEAD 即 `2762ce2`）。
**不新增端点、不改响应外壳**，但改了 **1 个错误码出口**与 **1 个响应头**（见下）。
全量 `mvn -B -o test` **BUILD SUCCESS**：**152 类 / 1420 例**（core 105/1036 + server 47/384）。

- **`1f32784` 增量同步的数据一致性 + 部署进度**。线上故障复盘：增量部署只按 diff 过滤写入行，
  于是三类数据在「顶点 id 漂移 / 跨层级移动」之后**永久残留或永久缺失**——旧边删不掉、
  孤儿 Scene / SceneText 留在库里、未重写的 SceneText 还指向已删除的锚点；另一条是 diff 拿不到
  `targetMaterials` ⇒ `vectors.added/changed` 恒空 ⇒ 场景建出来了、**文本一条没写**
  （闭合校验报 `SceneText=1665/24492`、`空场景=1925`）。修复口径是「**小表全量重写 + 差分清理**」：
  节点 / 边 / 场景改为小表全量重写，`removed` 边按**基线 id 映射**翻译后显式删除，
  场景元数据先清后写、SceneText 引用轻量校准（修 `leaf_ref` 悬空），HugeGraph 侧同步对齐
  （清边 / 清属性 / 顶点全量重写）。落点：`core/deploy/GraphDeployDiff`、
  `core/backend/{Neo4jBackend,HugeGraphBackend,HugeGraphClient}`、`core/deploy/GraphDeployer`。
  进度面修正**步骤顺序**（`diff` 恒在首位）与**汇总重复计数**，长耗时阶段
  （连接 / 建索引 / 闭合）保持 `total=0` 供前端渲染**不确定态**进度条；
  弹窗标题改成【图谱名@版本】（`web/src/pages/GraphManagement/AssetDetailDrawer.tsx`）
- **`044e394` 移除召回词组向量化素材**。`SceneMaterials` 从**三类**素材收成**两类**
  （`title_description` 合并 + `alias`）；`retrieval_profile.recallTermSets` **不再进向量**，
  字段仍留在场景元数据里供词法通道使用（⚠ 这条「词法通道」在 Milvus 侧**目前是空的**，
  ✅ **建图侧已落地**：独立词表 collection `graph_scene_text_lexicon`，见 [`docs/07-milvus-keyword-recall.md`](docs/07-milvus-keyword-recall.md)（**v3.6：U-1 ~ U-20 全部关闭、批次 0 ~ 5 全部完成**，47 个新单测 + 8 个真库联调测试全绿）；⚠ **检索侧改造仍未排期**）。
  ⇒ 同一份文档的 SceneText 条数与向量数都会下降，
  **增量部署会据此删掉旧的 `recall_term_set` 顶点**（这是预期行为，不是丢数据）
- **`338b6c6` 统一前后端日志**。新增 `core/logging/{AppLog,AppLogger}.java`（← `tools/logger.js`）
  与 `web/src/utils/logger.ts`：ISO 时间戳、级别控制、模块前缀、**凭据脱敏**与**超长截断**。
  后端补 HTTP 请求日志（`server/web/RequestLogFilter`：requestId / 耗时 / 慢请求 / 4xx / 5xx）、
  org-graph 发布与部署**全链路**、LLM / embedding / 图库 / SSH 隧道失败日志，
  并清理错级与逐连接噪音。**响应头新增 `X-Request-Id`**（前端每次请求都带、后端原样回显）⇒
  浏览器控制台与后端日志**凭同一个 id 串成一条链**。19 个 server 类与 3 个 core 类的日志出口
  从 `System.Logger` / slf4j 换成 `AppLogger`
- **`2762ce2` SSH 隧道失效 + 禁止增量静默降级**。隧道单例**复用前先校验监听存活**
  （`Session.isListening()`），失效则销毁重建；SSH 断开只清理自己的隧道；keepalive 改
  **10s × 10（≈100s）**避免网络抖动误判；**每目标连接前重新 `ensure`**（`GraphDeployer` 新增
  `TargetUriRefresher` 钩子），不再沿用入口处的地址快照——部署先跑分钟级向量化，
  等真正要写库时隧道可能已经没了。监听失败**只在端口已被占用**时复用，其它错误上抛。
  ⚠ **契约变更**：增量基线不可用时返回 **409 `ORG_GRAPH_DEPLOY_BASELINE_UNAVAILABLE`**，
  **不再静默降级为全量清图重写**（详见 `docs/02-api-contract.md` §2.7.4）
- **对拍面**：**7 份 golden 重刷**（生成器从删除前的副本临时取回，按 4 个 commit 逐个重跑），
  其余 24 份 md5 一字未动；新增 6 个测试类（`AppLogTest` 20 / `RequestLogFilterTest` 9 /
  `OrgGraphRequestLogsTest` 10 / `Neo4jBackendIncrementalTest` 5 /
  `GraphDeployerIncrementalTest` 2 / `DeployStepPlanTest` 5），台账 **#222–#228**，另有 **10 条刻意偏离**登记在 `docs/01-module-mapping.md` §6
- ⚠ **上游那 4 个 commit 里 Java 侧无对应物的部分**：`routes/vector-qa.js` 的任务与子进程日志、
  `tools/offline-model/*`（已随内网信封删除）、`proxyBuilderAgent` 的代理日志
  （Java **不实现代理**，台账 #212；台账 **#297** 起该端点随对话建图整体移除）、以及 `server.js` 的三个**进程级**兜底
  （`server.on('error')` / `unhandledRejection` / `uncaughtException`——Spring Boot 与容器
  restart 策略各自承接）。**请求内**的同步异常兜底有对应物（`RequestLogFilter` 的 catch）

**上游同步轮 2（Node 侧 3 个 commit，已交付，0 个新端点 / 1 个新响应字段）**

移植基线是上一轮的上游 HEAD `2762ce2`；本轮把此后新增的 3 个 commit **依次**合进 Java（`7b1d6c1` → `935125f` → `d4dfe35`，上游 HEAD 即 `d4dfe35`）。**不新增端点**，`GET /deploy-preview` 的 `targets[id]` **多一个 `content` 键**。全量 `mvn -B -o clean test` **BUILD SUCCESS**：**154 类 / 1433 例**（core 107/1049 + server 47/384）。

- **`7b1d6c1` 闭合校验升级为内容级 + 增量预演内容体检**（上游 19 个文件 / +2174 行，本轮主体）。此前的闭合校验只比**数量**：库里残留一片旧标题、Scene 的 `scene_type` 写成了别的值、SceneText 的文本被改过、`HAS_SCENE` 挂到了别的叶子上——**计数全对，部署照样判成功**。两个新模块把「内容」纳入判定：`core/backend/PropertyRegistry`（← `property-registry.js`，「哪些属性归部署链路管」的唯一登记表：`written` / `deprecated` / `managed` / `sceneCleanupKeys`，解决「字段下线后旧值在库里永久残留」）与 `core/backend/ContentCheck`（← `content-check.js`，纯函数：标题 / Scene 字段 / SceneText 文本 / `HAS_SCENE`·`HAS_TEXT`·关系边**端点身份**四类比对，两个后端与增量预演**共用同一套口径**）。配套：增量刷新补齐清理（关系边**整表重建**、已下线属性清理、场景锚点缺失**显式告警并跳过**、孤儿判定改按**期望 ROOT id** 豁免），`SCENE_UPSERT` 的 `title` 改从行里取（不再 `SET s.title=n.title`）、`TREE_NODE_CYPHER` 补 `n.title=row.name`，`HugeGraphClient` 补 `readVertexFields` / `dropVertexProperties` / `readEdges`，`readServerBaseline` 返回值多带 `raw`（供体检，**不参与 diff**）
- **`935125f` 两个默认值的「修正」**：上游只改了 `docker-compose.yml` / `deploy/k8s/*.yaml` / `.env.example` 里的**建议值**（`HUGEGRAPH_CLEAN_BATCH` 1000 → 500、`BUILDER_AGENT_MAX_ITERATIONS` 25 → 20），**两侧的代码默认值都没动** ⇒ Java 只落一行配置样例（`config/config.yml.example` 第 8 节；理由：HugeGraph 服务端 `evaluationTimeout=30s`，单批 1000 条清理会超时并整批回滚）。`BUILDER_AGENT_MAX_ITERATIONS` 在本仓**零命中**（builder-agent 是 Python 服务，不移植）⇒ no-op
- **`d4dfe35` `.env.example` 章节重排**：逐行核对后**没有任何新键**（新增行全是被移动的既有键）⇒ Java no-op：本仓没有 `.env.example`，Spring Boot 也不读 `.env`，对位文件 `config/config.yml.example` 的章节编号是本仓自己的
- **HTTP 面**：`GET /deploy-preview` 的 `targets[id]` 在 `hints` 之后多一个 `content`（`{ok, titles, scenes, texts, hasSceneAnchor, failures[], samples[]}`，失败文案是中文运维串，逐字进响应体）。期望侧按**真实落库口径**构造且**不触发向量化**（素材的 `embedding` 置空数组只为复用同一套 id 规则）；基线 `raw` 或内容期望任一缺失时落 `null`，**预演绝不因体检算不出来而 500**。前端预演卡片新增「内容体检」块（`web/src/api/orgGraph.ts` + `web/src/pages/GraphManagement/AssetDetailDrawer.tsx`，上游 patch 直接 `git apply` 落地，`npm run build` 通过）
- **对拍面**：**3 份 golden 重刷**（`graphbackend` +6579/−417 行、`deploy` ±66、`deployer-routes` ±14），**用例条数一条未变**（`caseCounts` 与上一轮逐字节相同），其余 28 份 md5 未动。⚠ 假驱动升级了 **5 处**，否则重刷出来的 golden 会**整体退化**（`deployFullHappy` 从 37 条语句的成功用例掉到 27 条即报错、hgDeploy 6 例全变闭合失败——台账 **#230**）。新增 3 个测试类（`ContentCheckTest` 9 例 / `PropertyRegistryTest` 3 例 / `HugeGraphBackendTest` 的 `computeOrphans` 1 例），台账 **#230–#235**，**4 条刻意偏离**登记在 `docs/01-module-mapping.md` §6（含 Node 的 `Map` → `ExpectedContent`/`Expected` record 拆分、`ORG_GRAPH_ASSETS_DIR` 不移植）
- ⚠ **本轮实测揪出一处主代码偏离（#232）**：`compareContent(null, …)` 在 Java 侧把 null 期望折成三个**空对象**，于是 `compareTexts` 把库里所有文本判成「多余」、`scenes.fields` 从 `{}` 变成「每字段 0/0」；Node 传的是 `null`，被 `instanceof Map` 守卫直接早退。已按 Node 口径修正并用 `ContentCheckTest.comparesContentWithoutExpected` 钉住（当前调用方挡住了这条路径，属**潜在**偏离，是新写的行为测试当场揪出来的）
- ⚠ **上游那份 324 行的设计方案 `docs/incremental-refresh-closure-design.md` 未整篇搬运**：它是「这次要做什么」的设计稿，做完之后有长期价值的只有口径部分，已折进 `docs/01-module-mapping.md` §4 的两行映射 + §6 的偏离表、`docs/04-integration-guide.md` §7 的 3 个 env 行，以及两个新类的 javadoc

**上游同步轮 3（Node 侧 3 个 commit，已交付，0 个新端点 / 0 个新响应字段）**

移植基线是上一轮的上游 HEAD `d4dfe35`；本轮把此后新增的 3 个 commit **依次**合进 Java（`b840d5e` → `e8ff8d2` → `4c13a11`，上游 HEAD 即 `4c13a11`）。三个 commit 全部围绕**同一件事**：HugeGraph 整库清理在真实 33k 顶点库上超时。上游一共只动了 **6 个文件 / 11 行**，是三轮同步里最小的一轮。**HTTP 面零变化**（无新端点、无新响应字段、无状态码改动），前端 `web/src` 与上游 HEAD 仍逐字节相同 ⇒ 不需要重跑 `npm run build`。全量 `mvn -B -o clean test` **BUILD SUCCESS**：**154 类 / 1435 例**（core 107/**1051** + server 47/384）。

- **`b840d5e` 清理批默认值 1000 → 100**：`hugegraph-backend.js:266` 的 `envInt('HUGEGRAPH_CLEAN_BATCH', 1000)` → `100`，`docker-compose.yml` 与 `deploy/k8s/graph-service-config.yaml` 的建议值 500 → 100。Java 落 `HugeGraphBackend` 的 `clampBatch(envInt("HUGEGRAPH_CLEAN_BATCH", 100d), 1000d)`；本仓没有 compose / k8s 清单 ⇒ 那两处建议值改落 `config/config.yml.example` 第 8 节。⚠ 这**推翻**了上一轮 `935125f` 记下的「建议配 500」——那条历史 bullet 保持原样，本节与 `docs/01-module-mapping.md` §6 说明后续被下调
- **`e8ff8d2` 同步实测数据（纯文档，零行为改动）**：上游 `.env.example` + `docs/hugegraph-milvus-design.md` 把「单批 1000 会超时、500 稳定」换成「**实测（33k 顶点库）100≈0.3s / 300≈29.5s / 500 直接超时并整批回滚**」。本仓没有 `.env.example` ⇒ 同一组数字落 `config/config.yml.example`、`docs/04-integration-guide.md` §7、`docs/00-migration-plan.md`、`GraphBuilderProperties.HugeGraph.cleanBatch` 的 javadoc、`application.yml` 的行内注释与本文件快速开始
- **`4c13a11` 清理轮次上限按数据量自适应**：`hugegraph-client.js` 的 `dropVertices` 里 `maxRounds` 从静态 `50` 改成 `Math.ceil(initial / batch) + 20`，且 `const initial = …` 被**提到 `maxRounds` 之前**（顺序也是这次改动的一部分）。这是 `b840d5e` 的直接后果：批量降到 100 之后，33k 顶点的库要 330 轮，静态 50 必然报 `HG_DROP_INCOMPLETE`「明明还在正常下降却判定未清空」。Java 落 `HugeGraphClient.dropVertices`（公式**与顺序**同步 + javadoc 写明原因）
- **对拍面：重刷了 0 份 golden**——三轮同步里第一次「上游改了实现，golden 却一个字都没变」。重跑了 `dump-graphbackend.js` / `dump-deploy.js` / `dump-deployer.js`，产物与仓内 **5 份** golden `diff` 无输出（逐字节相同），`caseCounts` 与用例条数一条未变，其余 26 份未重跑（本轮没有改动能波及它们）。⚠ **但这恰恰是最需要警惕的信号**：两处真改动**都落在语料盲点**——H 段假库在清理阶段恒空（`initial=0` ⇒ 一轮都不进 ⇒ `limit(<batch>).drop()` 那条脚本压根不发出），D 段最大库只有 9 个顶点且唯一触顶的用例还显式传了 `maxRounds`（静态 50 与 `ceil+20` 要 **51 轮以上**才分得出）。全量 **1433 例照样全绿**，一条也拦不住
- **补了 2 条 Java-only 行为测试 + 各 1 次反向验证**（上游这三个 commit **没有新增或修改任何测试文件** ⇒ Java 侧这 2 条是唯一防线）：`HugeGraphClientTest.dropVerticesAdaptiveMaxRounds`（类内 22 → **23** 例：5100 顶点 / 批 100 必须跑满 **51 轮**成功，断言 `initial`/`dropped`/`rounds` 与 51 条脚本都含 `limit(100).drop()`）与 `HugeGraphBackendTest.cleaningBatchDefaultsTo100`（类内 25 → **26** 例：**先 `clean=false` 铺库再全量部署**，收第二次部署的 3 条清理脚本，断言批量与 `CLEAN_ORDER`，并守卫 `cleaned.FunctionNode.initial > 0`）。反向验证（退回改动后实跑）分别报 `drop 超过最大轮次仍未清空: Scene 剩余 100` 与 `limit(1000).drop()` 断言红 ⇒ 两条都真的看得见改动。台账 **#236–#237**
- **刻意偏离：本轮无新增**。上一轮为 `935125f` 登记的那条（「只改建议值、代码默认值不动」）已按 `b840d5e` **重写**成「两轮下调分开处理」，见 `docs/01-module-mapping.md` §6；配置口径见 `docs/04-integration-guide.md` §7

**上游同步轮 4（Node 侧 3 个 commit，已交付，0 个新端点 / 4 处新响应字段）**

移植基线是上一轮的上游 HEAD `4c13a11`；本轮把此后新增的 3 个 commit **依次**合进 Java（`e6a6ce5` → `f07499e` → `e8b640e`，上游 HEAD 即 `e8b640e`）。这是四轮同步里**最大的一轮**：`f07499e` 单个 commit 就动了上游 **24 个文件 / +2838 −77 行**，给增量部署加了一整套「内容摘要基线 + 闭合对账」。全量 `mvn -B -o test -pl graph-builder-core,graph-builder-server` 连续三轮 **BUILD SUCCESS**：**189 类 / 2031 例**（core **134** 主类 / **132** 测试类 / **1374** 例 + server **83** / **57** / **657**，2026-11-16 实测）。

- **`e6a6ce5` docs 体系重排（纯文档，零行为改动）**：上游 65 files / +6445 −5175，把 `docs/` 整体重排成「业务模块 + 运维专项」两层，26 张 SVG 统一到 `docs/assets`、Excel 模板移入 `docs/templates`。本仓 `docs/00–05` 是**迁移工作区自己的编号体系**，两份文档树没有对应关系 ⇒ **无对应物**，只同步**失效引用**：`DeployTargets.java:146` 的注释与 `DeployManifest` 的 javadoc 改指上游新路径 `docs/modules/graph-database-sync.md` 的「部署清单」一节（理由见 `docs/03-parity-testing.md` **#296**）
- **`f07499e` 增量部署加内容摘要基线与闭合对账**（本轮主体）：上游新增 `content-hash.js`（93）/ `closure-hash.js`（352）/ `deploy-manifest.js`（391）/ `vector-closure.js`（215）四个基础模块，`closure.js` +302（闭合校验从「比数量」扩成**摘要 / ID 集合 / 向量标量 / 新鲜度 / 多余属性**五类，且**每类独立灰度**），`graph-deploy-diff.js` +125（向量差异从 `changed` 一态拆成 **`added` / `textChanged` / `metaChanged` / `unchanged` 四态**），`neo4j-backend.js` +224 / `hugegraph-backend.js` +183 / `milvus-store.js` +159（对账与清单指纹）。Java 落 **4 个新主类** `core/backend/{ContentHash 213, ClosureHash 626, DeployManifest 809, VectorClosure 405}`（core 主类 **130 → 134**）+ **17 个既有主类**改动（core 13 + server 4，其中 `DeployStepPlan` 的 hugegraph 步骤序列在 `prune` 之后插入 **`reconcile`**）；前端 `web/src/api/orgGraph.ts`（+78）与 `web/src/pages/GraphManagement/AssetDetailDrawer.tsx`（+79）**直接取上游原文**（本仓前端就是上游那一份），`DEPLOY_PHASE_LABEL` 里 `reconcile: '校准向量库标量'` 已在
- **`e8b640e` 基线边数只统计业务关系（修「增量永久降级全量」）**：清单只记**层级边 + `same_as` + `confusable_with`**，而基线回读把 `FunctionNode → Scene` 的 `HAS_SCENE` 锚定边也算了进去 ⇒ **只要图里有场景，回读边数必然多于清单** ⇒ 每轮都判 `baseline_count_mismatch:edges` ⇒ 增量**永久**降级全量。Java 并入 `DeployManifest.COUNTED_EDGE_TYPES` + `countBusinessEdges`（与清单**同口径**）。⚠ 这条在上一轮的基线里**两侧同错**，是本轮按上游 HEAD 重刷才对齐的
- **HTTP 面：0 个新端点、4 处响应字段变化**。① `GET /deploy-preview` 的 `targets[id]` 在 `hints` 之后、`content` 之前多一个 **`manifest`**（键序 `source, embeddingKey, model, dim[, rewriteAll, rewriteReason]`；清单读不到时整个键是 `null`，**预演绝不因此 500**）；② `diff.summary.vectors` 多 **`textChanged` / `metaChanged` / `pending`** 三个计数（`rewriteAll` / `rewriteReason` 由编排层按清单指纹覆写），明细侧键序是 `added, changed, textChanged, metaChanged, removed, unchanged, pendingKeys, rewriteAll, rewriteReason`；③ `hints` 的向量行改成 **`向量：新增 X · 改文案 Y · 改元数据 Z · 删除 W（共 N）`**；④ hugegraph 的部署步骤序列多一个 **`reconcile`**（`… vectors, prune, reconcile, closure`）。详见 `docs/02-api-contract.md` 的 `deploy-preview` 段
- **对拍面：5 份 golden 重刷**（四轮同步里最多的一次）——core 的 `deploy` / `deployer` / `graphbackend` / `vectorstore` + server 的 `deployer-routes`，`caseCounts` **一条未变**（改的全是既有用例的期望值内容），其余 26 份未重跑。⚠ **假驱动升级了 7 处 + Java 侧镜像 5 处**，否则重刷出来的 golden 会**整体退化**（假 driver 对未知字段 `record.get('props')` 直接抛「记录里没有字段 props」⇒ 部署用例当场整例失败）——**#230 的教训第二次应验**，台账 **#290**。判据四条：`grep -c '记录里没有字段'` = **0**、`closure.ok` 必须 `true`（neo4jDeploy **17** 例 / hgDeploy **7** 例全中）、语句数只增不减、`caseCounts` 一条未变
- **新增 1 个测试类**：`core/backend/IncrementalClosureHardeningTest`（**21 例 / 947 行**，非 golden 的行为测试），与上游新增的 `tests/incremental-closure-hardening.test.js`（**573 行 / 21 个 `test()`**）是 **21 : 21 的 1:1 对位**。上游另改的 4 个测试文件（`hugegraph-backend` +4 / `hugegraph-schema` ±2 / `neo4j-backend-deploy` +4 / `org-graph-deploy-progress` ±2）**全部由 golden 覆盖**，无需新写
- ⚠ **用 Node 真值重刷当场揪出 3 处主代码偏差（#292）**，本轮修的是第 3 处：Node 的 `embeddingFingerprint()` **永远**调模块级 `embeddingStatus()`（读 `process.env`），Java 却写成 `embedding == null ? null : …` ⇒ 指纹退化成 `sha16("undefined|undefined|NaN|undefined")` = `84a683ee2c5d008c`（真值 `8d49ffb87464115e`）⇒ `decideVectorRewrite` 判成 `embedding_changed`、**每次增量都全量重写向量，而部署仍报成功**。两个 backend 各加一个 `statusFallback`（按 env 现造的只读 `EmbeddingService`）收口。⚠ 这条与 **#236 互为镜像**：#236 是「**0 diff ≠ 没改坏**」，本条是「**diff 非 0 ≠ 是 golden 错**」——重刷出的期望值与 Java actual 不一致时，**先去上游找那行原文**，能对上原文的才算 golden 对
- ⚠ **`Map.of` 的每 JVM 随机盐让同一份 golden 在「2 例失败」与「15 例失败」之间完美交替（#293）**：`expected` 与 `actual` **等长**、逐字段**零差异**，看着像间歇性竞态，实际是确定性的键序漂移。⇒ **新立纪律：凡是要进 golden 的 `Map` 一律 `LinkedHashMap`**（`Map.of` / `Map.copyOf` / `HashMap` 都不行）
- **刻意偏离：本轮新增 8 条**（见 `docs/01-module-mapping.md` §6）：① `DeployManifest.defaultManifestPath` 以**进程工作目录**为基准（Node 是 `__dirname/../..`）；② `VectorStore.supports(capability)` + 4 个 `CAP_*` 能力位替代 Node 的 `typeof store.X === 'function'` 运行时探测；③ `actual` 侧的 `hashes` / `hashRecords` / `hashDigests` / `idSets` / `propKeys` 五个键走 `DeployClosure.ActualSide` 旁路（Node 是「先挂上、算完再 `delete`」；⚠ `actual.vectorStore` **仍在 actual 里**）；④ `DeployManifest` 用注入 `LongSupplier clock` 替代 Node 的全局 `Date` 钉桩；⑤ **凡进 golden 的参数 `Map` 一律 `LinkedHashMap`**（`Map.of` 有每 JVM 随机盐，#293）；⑥ `e6a6ce5` 无对应物（#296）；⑦ `withTimeout` 用 `Future.get(3000)` + 守护线程池 `META_POOL`，不是 JS 的 `Promise.race(setTimeout)` ⇒ golden 的 `sleeps` 里不该出现那条 3000，harness 侧改成「**触发才记账**」来对齐；⑧ `embedding == null` 时用 env 现造只读 `EmbeddingService` 取状态，对齐 Node 的模块级 `embeddingStatus()`（#292）

**Phase 4 — vector-qa 向量质检域（**V0–V8h 已交付**，只剩 V9 的「nginx 灰度切换 + 前端真机联调」两步——两步都要宿主机，沙箱里做不了 ⇒ 记为遗留）**

原本列在「明确不移植」里的向量质检域，宿主已决定**也移植过来**。方案、工作量与批次计划
单独成文：[`docs/05-vector-qa-migration-plan.md`](docs/05-vector-qa-migration-plan.md)（**2479 行**），
契约冻结落在 [`docs/02-api-contract.md`](docs/02-api-contract.md) **§7**。

> ⚠ **本节（含下面各批次台账）里的 `@Bean` 数、Bean 覆盖点数、测试类数与用例数，口径都是「迁移工作区」的**
> ——那边没有前端同源托管（`WebStaticConfiguration`）与内置模板库（`BuiltinTemplateLibrary`），
> 却还带着后来被删掉的**离线信封**测试类。所以下文出现的「`@Bean` 总数仍 **19**」「**19 → 20**」
> 「**20 → 26**」「Bean 覆盖点 **17 → 18 → 24 → 25**」「**183 类 / 2009 例**」等数字
> **不要照搬到本仓**。**本仓合入 Phase 4 之后的实测值**：`GraphBuilderServerConfiguration` 的 `@Bean`
> 是 **20 → 28**（Phase 4 净增 8 个）、`docs/04` §4 的 Bean 覆盖点表是 **18 行 → 27 行**、
> 全量测试是 **188 类 / 2010 例**（core **131** 类 / **1353** + server **57** 类 / **657**，
> `mvn -B -o clean test` **BUILD SUCCESS**、0 失败）；⚠ **上游同步轮 4 之后为 189 类 / 2031 例**
> （core **134** 主类 / **132** 测试类 / **1374** + server **83** / **57** / **657**，2026-11-16 实测）；
> ⚠ **本轮下线 `/audit` 与 `/eval-dataset` 之后为 177 类 / 1783 例**（core **131** 主类 / **123** 测试类 / **1317**
> + server **83** / **54** / **466**，2026-11-17 实测；Windows 上 32 例路径分隔符失败）。

- **规模**：Node **3079 行**（`routes/vector-qa.js` 998 + `tools/vector-qa/*` 2081 / 7 文件）、
  **19 个端点**（`/api/vector-qa/**`，与 `/api/org-graph/*` 的 49 个**分开计数**）⇒
  Java 预计 ~~≈8800 行 / ≈30 个类~~ → ~~≈11100 行~~ → ~~≈11600 行~~ → ~~≈12400 行~~ → ~~≈13000 行 / ≈33 个类~~
  → **实测 17098 行 / 53 个类 ≈ 5.6×**（⚠ **原计划少了 20 个类**，多出来的全是原计划里没有的类，
  `docs/05` §4.2 逐个写了为什么必须单独成类）
  （`core/vectorqa/` 14 → **28**（含 `core/json/JsObjectKeys` 这个**不属于 vector-qa** 的共享工具类；
  V3b-5 **零新类**（只把 `VectorQaCsvExport` 从 45 行扩到 **668** 行）、**V4 新增 1 个**
  （`VectorQaEvaluate`）、**V5 新增 4 个**（`VectorQaEmbed` / `VectorQaException` /
  `VectorQaEmbeddingPort` / `VectorQaEmbeddingAdapter`）、**V6 新增 2 个**（`VectorQaWorker` /
  `VectorQaWorkerMain`）、**V7 新增 1 个**（`VectorQaDetailRows` **177 行**：14 张明细表的
  「JSON 行 → 具名 record」还原层，Node 侧没有对位物）⇒ **28 个 / 11022 行**，
  加 `core/text/JsUtf8` 123 + `core/json/JsNumberNode` 142 + `core/json/JsObjectKeys` 118
  ⇒ **core 侧 vector-qa 相关 31 个类 / 11405 行**）
  + **server 侧 22 个类 / 5693 行**（V2b 的 **6** 个 **716** 行 + V6 的 **3** 个 **705** 行
  ——`VectorQaWorkerLauncher` SPI + `ForkedJvmVectorQaWorker` / `InProcessVectorQaWorker`
  两个实现，⚠ 三个都被 V7 各扩了一点——+ **V7 起始的那一组 13 个 4272 行**（**V8d** 起多一个
  `VectorQaOptionsFilter`、**V8e** 起再多一个 `ContentTypeWriter`；台账 **#280** / **#281** / **#284**）；
  ⚠ **V8 又 +16 行**：`VectorQaDetailRows` 抽 `jsonValue` 包内 seam **169 → 177**、
  `InProcessVectorQaWorker` 修 `alive()` 竞态 **131 → 139**，两处各 +8 行注释；
  ⚠ **V8b 又 +161 行**（server 侧）：`VectorQaJobRegistry` 加 `cancelAllInFlight()`
  **1135 → 1202**、`VectorQaMaintenance` 装 shutdown hook **86 → 178**、
  `ForkedJvmVectorQaWorker` +2 行注释 **416 → 418**（core 侧只 +1 行注释：
  `VectorQaWorkerMain` 把「双保险」的落点从「刻意未装」改成「V8b 起已装」）；
  ⚠ **V8c 又 +15 行**（只动 `VectorQaController` **104 → 119**：一行注解从绝对前缀改成
  相对路径 `{"", "/**"}` + 15 行「两级 `@RequestMapping` 是拼接不是覆盖」的警示注释）；
  ⚠ **V8d 又 +136 行**（server 侧）：新增 `server/web/VectorQaOptionsFilter` **108**、
  `VectorQaController` **119 → 124**（抽出 `urlOf`，controller 与 filter 共用同一份 URL 拼法）、
  `GraphBuilderServerConfiguration` **+23**（第 **27** 个 `@Bean` 的 javadoc + 注解与方法 + import）；
  ⚠ **V8e 又 +211 行**（server 侧）：新增 `server/web/ContentTypeWriter` **155**、
  `VectorQaController` **124 → 139**（`write` 里 `Content-Type` 改走 `ContentTypeWriter`）、
  `VectorQaLogSink` **60 → 84**（生产出口从 `System.Logger` 换成 SLF4J）、
  另有两处**不属于 vector-qa 计数**的 org-graph 侧改动：`AuditStreamController` **135 → 143**
  （SSE 的 `Content-Type` 同族 bug 一并修掉）与 `GraphBuilderToolsController` **+9**（纯 javadoc 纠正）；
  ⚠ **V8f 又 +73 行**（server 侧）：`VectorQaJobRegistry` **1202 → 1265**（`cancelAllInFlight()`
  的逐 job 认领 + `releaseClaims`）、`VectorQaMaintenance` **178 → 188**（两处「天然幂等」的假 javadoc
  据实纠正）；⚠ **V8g 又 +15 行**（server 侧）：`VectorQaJobRegistry` **1265 → 1280**
  （把认领 + 取消并进**同一次持锁**，`cancelAllInFlight()` 对 `pumpRuns()` 原子）；
  ⚠ **V8h 又 +123 行**（server 侧，**零新类 / 零新 `@Bean` / 零改 `pom.xml`**）：
  `VectorQaMaintenance` **188 → 296**（「**关停轮次闩**」= `roundLock` + `roundLatch` +
  `enterRound()` / `exitRound()` + 上界常量 `ROUND_JOIN_MILLIS` ≈ **11 s**）、
  `VectorQaLogSink` **84 → 99**（据实补上「换了 SLF4J 也**不**保证接收方那一刻还活着」那条边界），
  ⚠ `VectorQaJobRegistry` **一行未改**（md5 仍 `e5edf72c…`）
  ⇒ 上面**每一个合计数都已按 V8h 之后的实测值回填**（`716 + 705 + 4272 = 5693`、
  `11405 + 5693 = 17098` 都真加过一遍）；
  ⚠ 经 V1a / V2a / V2b / V3a /
  V3b-1 / V3b-2 / V3b-3 / V3b-4 / V3b-5 / V4 / V5 / V6 / **V7 十三次实测校准**后上修（V3b-3 一次加了 **1399** 行只对应
  **237** 行 Node = **≈5.9×**，V3b-4 加了 **1229** 行只对应 **≈300** 行 Node = **≈4.1×**，
  V3b-5 加了 **623** 行只对应 **52** 行 Node = **≈12.0×**（分母最小的批次里倍率最高的一次），
  V4 加了 **1013** 行只对应 **161** 行 Node = **≈6.3×**，
  V5 加了 **766** 行只对应 **103** 行 Node = **≈7.4×**（按整文件 134 行算是 **≈5.7×**），
  V6 加了 **1169** 行只对应 **105** 行 Node = **≈11.1×**——⚠ 这是**第一次一个批次同时动
  core 与 server**：core 侧 **594** 行（**≈5.7×**）+ server 侧 **575** 行（fork 接缝与两个实现，
  Node 侧那半是 `child_process.fork` 的**三行调用**，倍率天然失真），
  **V7 加了 3757 行对应 998 行 Node = ≈3.8×**（按 **855** 行纯代码算 **≈4.4×**）——
  ⚠ 是 Phase 4 各批里**最低**的倍率：路由层没有数值口径要复刻，
  **倍率可以当「这一面有没有算法」的粗判据**，
  **V8b 加了 168 行对应 0 行 Node**——父进程的关停保险 Node 侧**根本没有对位物**
  （Node 的 fork 子进程靠 `process.on('disconnect')` 自己退），
  **V8c 加了 15 行同样对应 0 行 Node**——Spring 的注册路径 Node 侧也**没有对位物**
  （Node 的分发器由宿主挂载点决定谁调它），
  **V8d 加了 136 行也基本对应 0 行 Node**——那三条 CORS 头 Node 侧**有**对位物
  （`routes/vector-qa.js:973`，V7 就移植进 `VectorQaRouter` 了、**在 golden 里**），
  但「**谁在哪一层答这一发**」没有：Node 的分发器直接挂在 `server.js` 的 `req` 上、天生第一手，
  Java 的前面还站着 `DispatcherServlet` 与它的一整套默认应答，倍率在这三处都没有意义）,
  原因是 Node 的行数**不反映**工作量、而 Javadoc 里的口径证明是 Java 侧独有的开销，
  见 `docs/05-vector-qa-migration-plan.md` §8.1），
  **零新增第三方依赖**（POI 已在、`spawn`→`ProcessBuilder`、`crypto`→`SecureRandom`）
- **前端不移植**（`web/src/pages/VectorQa/*` + `web/src/api/vectorQa.ts`，2279 行 /
  **39 个 interface**）⇒ 第一约束是**契约冻结**，验收含「前端一行不改跑通全流程」。
  V0 已把 39 个 interface 与 Node handler 逐条核对，核出 **10 条「键存在性 / 形状」规则**
  （`activity` 恒存在且排在最后、进度在 embedding 侧**摊平**而在 runs 侧**嵌套**、
  `headline` 三种形状、6 个「旧运行没有」的键是**条件缺席**而不是 `null`、
  `TaskListItem` 是投影、测试集磁盘态与摘要态**两种形状**、`f.<字段>` 过滤前缀…），
  明细见 `docs/05-vector-qa-migration-plan.md` §3.4 与 `docs/02-api-contract.md` §7.4
- **四个决策已拍板**（`docs/05-vector-qa-migration-plan.md` §0）：计算子进程 **fork JVM**
  （fat jar 场景走 `PropertiesLauncher`）、**单副本**、**整条前缀一次切且禁止与 Node 双跑**
  （`GET /tasks` 每次都惰性清理过期任务，而「是否在忙」只认本进程的作业表 ⇒
  双跑时一方会删掉另一方**正在跑**的任务目录）、POI 由宿主引入
- **新架构面**：Node 用 `spawn` 拉 `worker.js`（清空 8 个模型 Key、IPC 报进度、
  SIGTERM→5s→SIGKILL、父死子亡）⇒ Java fork 一个 JVM 跑 `VectorQaWorkerMain`，
  进度改走 **stdout JSON Lines**，父死子亡改走 **worker 侧父 PID 轮询（1 s，`ProcessHandle.of(ppid)`
  为空 / `!isAlive()` / `startInstant` 变了即 `System.exit(2)`，退出码对齐 Node 的 `disconnect`）
  + 父进程 `addShutdownHook` → SIGTERM → 5 s → SIGKILL** 双保险（已拍板，`docs/05-vector-qa-migration-plan.md` §5 D1）；⚠ 连带后果是**必须有 fat jar**——
  ✅ **这条前置已在 2026-11-11 实测关闭**：`mvn -B -o -DskipTests package` 离线出 44 MB fat jar，
  7 个 `repackage` 构件全在本地仓库（`docs/00-migration-plan.md` §8 第 9 条已翻 ✅）。
  ⚠ 而且 **`PropertiesLauncher.class` 随默认的 `JarLauncher` 布局一起打进了 jar** ⇒
  V6 的 fork **不需要改 pom**（不必切 `<layout>ZIP</layout>`），实测
  `java -cp graph-builder-server-1.0.0.jar -Dloader.main=…GraphBuilderApplication
  org.springframework.boot.loader.launch.PropertiesLauncher --spring.main.web-application-type=none`
  → `Started GraphBuilderApplication in 2.365 seconds`（`BOOT-INF/classes` 与 `BOOT-INF/lib`
  都被解析到、`StartupReconciler` 自检正常）
- **20 条数值与字节级红线**（`docs/05-vector-qa-migration-plan.md` §6）：f32 小端、
  归一化必须 float64 且累加序不变、余弦每次夹取、numpy 口径分位数、
  `Float64Array.sort` vs `Arrays.sort` 的 `-0.0`/NaN、`round4`、`EXACT_PAIR_LIMIT=30M`
  的近似降级分支、CSV 的 BOM+CRLF、矩阵生成的三值条件。
  **V3b-4 之后的落地进度**（⚠ V3b-3 的 `buildPairs` 家族**不新增红线**，只是给第 **5** / **6** /
  **18** 条各加了一处钉子：`Float64Array.sort` 的数值序由本批**新提成的公共 API**
  `VectorQaMaths.sortValues(double[])` 承接（`correctMargins` 与 V3b-4 的 `interVals` 共用一处实现）、
  `summary` 里**只有** `lowMarginMax` 过 `round4` 而 `wrongRatePct` / `lowMarginPct` **原样回显**、
  两条归一化缺省是 `pairWrongRatePct` **50**（区间 `[1,100]`）/ `pairLowMarginPct` **5**
  （⚠ 区间是 **`[0,50]`** 而不是 `[0,100]`））：✅ 已钉死 **9 条**（1–7 / **8** / 9，其中 2–5、7 由
  F 段 55 例 + 46 处反向验证钉住，**6 的 NaN 排序次序与 9 的 `nearestCombos` 枚举由 V3b-1
  的 G0 段 159 例 + 93 处反向验证补齐**，**8 的近似分支本体由 V3b-4 的 G 段 32 例真跑关闭**
  ——`docs/05` §12 的 **R3 已翻 ✅**，20 条红线里再没有开着的 R 项）、
  ✅ V1a 已落地 **4 条**（13–16 存储面）、✅ V3b-1 另落地 **1 条**（18 参数归一：`intIn` /
  `numIn` / `pick` 三者的**相反**口径 + 五条错误文案的顺序与互斥关系）、
  🟡 部分钉住 **1 条**（12 相似度矩阵：**写盘格式那一半已由 V3b-4 落地**——BOM 只一次 /
  行尾恒 CRLF / 前两行表头**各两个**前导逗号 / `toFixed(6)` / 写 `.tmp` 再改名，五条全钉死；
  剩下的**生成条件三值逻辑**（`existsSync(matrix) || excluded.size ? null : matrix`）在
  `routes/vector-qa.js` 的 run handler 里，属 **V7**）、
  ✅ **V3b-5 另落地 2 条**（**10** CSV 的 BOM+CRLF：BOM 只在开头一次 / 行尾恒 CRLF 且最后一行也有 / 表头取 `label` 且照样过 `csvCell`；**11** `DETAIL_COLUMNS` 的 **11 张表 / 101 列**逐表列序 + 每个 getter 的拼接口径）、
  ⚠ **V4 不新增也不关闭任何红线**（`evaluate.js` 复用 V3b-5 已钉住的 `BY_ID_COLUMNS` 与 `toCsv`，
  J 段另给第 **5** 条钉了一处「`rejectionSweep` 遇 NaN 早退成空表」的旁证）、
  ⬜ 未开工 **3 条**（17 / 19 / 20 属 V7）
- **实测量级已就位**：Node 仓库 `data/vector-qa/tasks/vq-1793850544563-89f23f/`（15MB）
  是一份跑完的真实任务——**373 个 ID / 1005 条文本 / 943 去重 / dim 1024**，
  `U` 矩阵只有 7.4MB、两两对 444,153（离 30M 阈值差 **67 倍** ⇒ 走 exact 分支），
  一个 `done` 运行留下 11 个明细文件共 5211 行。它当**本机端到端冒烟**语料，
  **不提交进仓库**（提交的夹具走 `parity/build-binary-fixtures.js` 新增一个缩小版 xlsx）
- **工作量与计划**：~~≈44 人日~~ → ~~≈42 人日~~ → ~~≈41.5 人日~~（⚠ 区间 38–52 / 单人 8–10 周 / 两人约 5 周那套**推算基数已作废**，改以**逐批实测相加 ≈32.5 人日**为准，见 `docs/05` §8.3 的合计行），
  拆成 **V0–V9**（V0 契约冻结 → V1 core 地基 → V2 workbook SPI → V3a/V3b 数值核 →
  V4 evaluate → V5 embed → V6 worker+fork → V7a 只读 8 端点 → V7b 写 11 端点 →
  V8 反向验证 ≥60 处 → V9 文档与联调；⚠ **V3 实际已拆成六批**：V3a + V3b-1…V3b-5，
  V7 也会拆成 V7a / V7b ⇒ 真实批次数约 **14–16**）；测试数预计 **1483 → ≈1835**
  （✅ **V7 + V8 + V8b + V8c + V8d + V8e + V8f + V8g + V8h 之后已落地 2009 例 / 183 类，超出原估上沿**；⚠ V4 与 V5 那两次「1738」是
  **同数不同构**——core 1374→1380、server 364→358，后者是 `NodeParityTest` 的 6 例因工作区外
  `data/` 目录消失而**整类自跳过**；V6 起 server 是 358→**366**，那 6 例仍自跳过、新增的 8 例来自
  `VectorQaWorkerLauncherTest`；**V7** 起 server 366→**563**、core 1390→**1398**，
  **V8** 是纯验证批、只补 7 条断言 ⇒ **1961→1968**，**V8b** 净增 1 类 / 9 例 ⇒ **1968→1977**，
  **V8c** 净增 1 类 / 6 例 ⇒ **1977→1983**，**V8d** 净增 1 类 / 9 例 ⇒ **1983→1992**，
  **V8e** 净增 2 类 / 13 例 ⇒ **1992→2005**，**V8f** 净增 **0** 类 / **2** 例 ⇒ **2005→2007**，
  **V8g** 净增 **0** 类 / **1** 例 ⇒ **2007→2008**，**V8h** 净增 **0** 类 / **1** 例 ⇒ **2008→2009**）、
  `verify-goldens.sh` 参与校验 **22 → 23** 条（✅ V1a 已到 23；V1b / V2a / V2b / V3a /
  V3b-1 / V3b-2 / V3b-3 / V3b-4 / V3b-5 / V4 / V5 / V6 / **V7** / **V8** / **V8b** / **V8c** / **V8d** / **V8e** / **V8f** / **V8g** / **V8h** 都不新增生成器条目——
  ⚠ V7 只往 README 的 bash 块里补了 `--routes-out=` 一行，而门禁的命令清单**直接从那个块里抽**
  ⇒ 第三份 golden 自动进了漂移门禁、脚本本身一行没改）
- **V1a 已交付（存储层，`core/vectorqa/` 4 个类）**：`VectorQaIds`（两个 ID 正则 +
  `newId` + `sha256`）、`VectorQaStore`（任务生命周期 / 14 个路径 / 原子写 / TTL 与过期清理 /
  向量文件读写）、`VectorQaVectors`（f32 **小端**编解码 + 索引）、`VectorQaJsonl`（行式 JSON）。
  对拍语料 `parity/dump-vectorqa.js` → `vectorqa-golden.json`（A 段 **89 例**），
  Java 侧 6 个测试类 / **43 例**，反向验证 **14/14 处真 RED**（含把 `\z` 改回 `$`、
  f32 改大端、TTL 改 8 天、任务名判断加 `trim`、`listTasks` 改正序、`now=0` 不再当缺省、
  tmp 名改 `.tmp2`、`taskDir` 拆掉 ID 校验、`prune` 忽略 `isBusy`、过期边界 `>=` 改 `>`）。
  ⚠ V1a 交付时记的 golden md5 `7bc22c1d…` **有误**，实跑复算值是 `d4ac4377…`
  （本轮 V1b 复核时发现，见 `docs/03-parity-testing.md` 台账 **#223**）
- **V1b 已交付（文本抽取层，`core/vectorqa/` 再加 3 个类）**：`VectorQaSheet`（工作表只读视图，
  保留「`rows` 可以整个不存在」与「行可以比表头短」两处 JS 形状）、`VectorQaConfig`
  （`DEFAULT_CONFIG` / `suggestConfig` / `suggestIntent` / `normalizeConfig` / 两套 validate /
  `intentSummary`）、`VectorQaTexts`（`cellText` / `splitCell` / `extractTexts` / `buildPreview` /
  `uniqueTexts` / `queryWarnings` / `withoutIds`）。对拍语料在同一个生成器里加 **D 段 113 例**
  （`config` 68 / `texts` 45），golden 变成 **202 例 / 125365 字节**，
  md5 `3cd6046b225c2ba4be45d7b898238f6e`（**A 段 89 例逐字未变**，已用子对象比对实证）；
  Java 侧再加 2 个测试类 / **21 例**，反向验证 **24/24 处真 RED**。
  六条最要命的 JS 口径：`str()` 只对字符串 trim 且走**宽空白集**、`emptyValues` 只有**非数组**
  才回落 `['无']`、`inLibrary` 是 `!(x === false)`、`separators` **不 trim**、
  `split` 的分隔符是**字面量**（`''.split('')` 是 `[]`）、`valueCounts` 稳定排序 + 截断到 20 种。
  ⚠ 新登记 **#222**：`cellText` 的数值**不能**复用 `JsonValues.jsString`——它对数字走
  `Json.numberText`，而后者在 `|x| >= 1e21` 时退回 `Double.toString` ⇒ 给出 `"1.0E21"`，
  而 JS 的 `String(1e21)` 是 `"1e+21"`（xlsx 里出现大数就会分叉）
- **V2a 已交付（CSV 通道，`core/vectorqa/` 再加 3 个类 + `core/text/` 1 个类）**：
  `VectorQaWorkbook`（`{sheets}` 壳 + `summarizeSheets` / `getSheet` 两个纯函数）、
  `VectorQaCsv`（**577 行**，`readCsv` 的 Buffer 与字符串两条通道）、
  `VectorQaTextFormatException`（带 `branch()` 的拒绝异常）、`core/text/JsUtf8`
  （WHATWG UTF-8 解码，123 行）；`VectorQaSheet` 加 `of(name, headers, rows)` 工厂与 `toJson()`。
  对拍语料在同一个生成器里加 **C 段 109 例**（`csv` 87 / `workbook` 22，拆两段是因为
  Java 的覆盖守卫是「一个测试类守一段」），golden 变成 **311 例 / 154972 字节**，
  md5 `4e2208fdcecf03b75dfca3f631dbd67f`（**A 段 89 + D 段 113 例逐字未变**，已用子对象比对实证）；
  Java 侧再加 2 个测试类 / **30 例**，反向验证 **46/46 处真 RED**。
  ⚠ 这一批的要害是**语义不在被测模块里**：`workbook.js` 的 `readCsv` 只有三行，真正的口径散在
  `node_modules/xlsx/xlsx.js` 的四处 ⇒ Java 按调用顺序**逐层复刻**（`readSync` 的首字节分发 →
  `read_plaintext` → `parse_xlml` 的 opening 嗅探 → `PRN.dsv_to_sheet_str`），
  并把依赖内部的 6 段关键源码**原文抠进 golden**（新立**纪律 10**，台账 **#225**：
  宿主一升级 xlsx 这些串就变 ⇒ golden 变 ⇒ `assertSources()` 红）。
  六条最容易移植错的口径：`raw:true` 让类型识别整段短路（数字 / 日期 / `TRUE` / `=公式`
  **一律字符串**，SSF 完全不参与）、空格子 `t:'z'` 不进表但 range **照样生长**
  （`defval:''` 补出矩形）、引号只在**格子首字符是引号**时翻转 `instr`、收尾 `finish_cell`
  有条件 `end - start > 0`（**尾随换行不多出一行**）、**表头 trim 而数据行不 trim**
  （JS trim 吃 U+FEFF ⇒ 「双 BOM」那例第二个 BOM 是被 trim 吃掉的，不是被 debom 吃掉的）、
  嗅探窗口只有前 **1024** 字符。
  另三条只在首字节分发上成立：分发看的是 **`bstrify` 之后**的字节（⇒ `0xD0` / `0xFF` / `0x89`
  三个分支不可达）、`firstbyte` 缺位是 **NaN** 而 `NaN <= 12` 为假（⇒ Java 哨兵必须取 `0x100`，
  取 `0` 或 `-1` 会让内容为 `"1"` 的 CSV 被当 DBF 拒收）、`guess_sep` 按（计数，权重）**升序**排后
  `pop()` 取最后一个（一个都没数到 ⇒ **恒选逗号**）。
  ⚠ 新登记 **#226**（已登记的行为分叉）：`.csv` 里装 **HTML 表格**或 **SocialCalc 存档**时
  Node 走 SheetJS 旁路解析器成功返回、Java 明确拒绝（`branch()` = `html` / `eth`），
  golden 照实记 Node 的产物、测试同时断言两边（#69 同法）。
  ⚠ 这里当时写的「**V2b 会把 `zip` / `cfb` 两支改成转交 POI 的 `WorkbookReader`**」
  **已在 V2b 证伪、未做**（台账 **#231**）：Node 的 `readWorkbook` 在这两支上**同样失败**
  （`zip` 交 SheetJS 自己的 zip 解析、`cfb` 交 `parse_xlscfb`，都不经过 POI），
  而 `readCsv` 因为 `type:'string'` 先 `bstrify`（把 `0xD0` 解出的 U+FFFD 重新编码成
  `EF BF BD`）**永远到不了 `cfb` 支** ⇒ 两支保持「明确拒绝」才是对的。
  ⚠ 新登记 **#227**：`Buffer#toString('utf8')` 是 WHATWG 口径，与 JDK 的 `new String(bytes, UTF_8)`
  在**代理区**上替换粒度不同（`ED A0 80` ⇒ 3 个 vs 1 个 U+FFFD）⇒ 新增 `core/text/JsUtf8`。
  ⚠ 新登记 **#228**：反向验证 46 处里 **5 处第一轮 GREEN**，没有一条是等价变异，全是语料盲区
  （`sniffWindow` 不截断 / `instr` 去掉首字符前置 / `parse` 不剥 BOM / `firstEight` 不做 `& 0xFF`
  四条属「入参让两支收敛」，`Workbook.toJson` 无条件写 `sheets` 属「产物没进 golden」）⇒
  补 4 例 golden + 1 个 Java-only 测试后 46/46 真 RED，「跑绿先怀疑夹具」累计 67 → **72** 处。
  ⚠ 端点数仍是 **0**（`/api/vector-qa/**` 在 Java 侧还是 404），要到 V7 才有；且 V2a **零新增第三方依赖**（纯 core，连 NIO 都不碰 ⇒ 宿主无需注册 SPI）。
  ~~**V2b 才会引入 `WorkbookReader` SPI**~~ → ✅ **V2b 已引入**，见下面那条
- **V2b 已交付（xlsx 通道 = `readWorkbook`，Phase 4 第一次动到 server 侧）**：
  `server/spi/WorkbookReader`（42 行，AOA 读取接口）、`server/adapter/PoiWorkbookReader`
  （92 行，默认实现；入口先过 `isPoiReadable` 守卫，只放行 `zip` / `cfb` / `biff` 三个 label）、
  `server/config/WorkbookReaderConfiguration`（41 行，`@ConditionalOnClass(XSSFWorkbook.class)`）、
  `core/vectorqa/VectorQaBinaryFormats`（200 行，`firstbyte` 的 **buffer 支** + `readSync`
  的分发 `switch`）、`core/json/JsNumberNode`（142 行，JS 数字字面量的 JSON 节点）
  + `Json.jsNumber(double)` 工厂；另把 2D-2 的 `PoiXlsxTextExtractor.Grid`（私有内部类）
  **提出成三个包级类** `SheetJsCell`(219) / `SheetJsRange`(150) / `SheetJsGrid`(172)，
  `PoiXlsxTextExtractor` 499 → **116 行**。净增主代码 **≈675 行**（新增 1058 − 收缩 383），
  其中 **541 行是提取、517 行新写**。
  对拍语料在同一个生成器里加 **B 段 40 例**（B1 8 / B2 18 / B3 10 / B4 4），生成器
  1485 → **1730 行**并加 `--server-out`，于是**一次跑写两份 golden**（⚠ V7 又加 `--routes-out`
  ⇒ 现在是**一次跑写三份**）：core 那份
  **311 例 / 154972 字节逐字节未变**（`cmp` 实证），server 新那份
  `vectorqa-workbook-golden.json` **40 例 / 28940 字节**，md5 `ae45e633a364d398a2b2147e53cbb594`、
  **16 条机械抽取串**。Java 侧新增夹具 `VectorQaWorkbookGolden`（381 行）+ **3 个测试类 / 27 例**
  （`PoiWorkbookReaderTest` 18 / `WorkbookReaderConfigurationTest` 3 / `VectorQaBinaryFormatsTest` 6），
  反向验证 **26 处 → 25 RED + 1 条可证明等价（ⓒ，vector-qa 系列的第一条）**。
  ⚠ 这一批最要紧的四条口径：
  ① **`raw` 在两条通道里指的是不同调用的不同参数**（台账 **#229**）——`readCsv` 给
  `XLSX.read` 传 `raw:true`，`readWorkbook` **两个调用都不传** ⇒ `make_json_row` 的
  `raw = o.raw || !hasOwnProperty(o,"raw")` 求值为 **true** ⇒ 数字/布尔**保留原类型**、
  日期是**序列号**、**SSF 整段不参与**（`core/text/SheetJsFormat` 在 vector-qa 里一处都不用，
  这与 V2a 那轮写下的「xlsx 走 SSF、csv 不走」正好**都是错的**）。
  ② **首字节分发是两套**（台账 **#230**）：`readWorkbook` 是 `type:'buffer'` ⇒ 看**原始字节**，
  于是 `0xD0`(cfb) / `0xFF`(utf16) / `0x89`(png) 三支**在这条通道上可达**（`readCsv` 上不可达）；
  且 Node 的回落支带 SheetJS 的**类型猜测**（`"TRUE"` → 布尔、数字串 → 数字）⇒ 同一个 CSV
  字节串经 `readWorkbook` 得到的数字**是数字**、经 `readCsv` 得到的**全是字符串**，
  B 段那 7 例回落用例只能**逐例记 Node 的产物**、不能从 C 段推。
  ③ **`<dimension>` 有三道门槛**（台账 **#232**，2D-2 那批被出口掩盖了）：正则
  `dimregex = /"(\w*:\w*)"/` **要求 ref 里有冒号** + 只在 `slice(ridx, ridx+50)` 的
  **50 字符窗口**里找 + 找到后还要过 `parse_ws_xml_dim` 的有效性检查
  （`d.s.r<=d.e.r && d.s.c<=d.e.c && d.s.r>=0 && d.s.c>=0`）⇒ **单元格 dimension
  `<dimension ref="A1"/>` 不被采纳**，会回落到 refguess；倒序 ref（`B1:A2`）被有效性检查挡掉。
  之所以 2D-2 没发现：`sheetEntry` 会把表头行切掉再滤空表头，「1×1 全空」与「零行」产物相同、
  `toCsv` 两边都给 `""` ⇒ 只有 V2b 这种**直接钉 AOA 形状**的出口才看得见。
  ④ **数字要按 JS 字面量写**：`1e21` → `1e+21`、`1e-7` → `1e-7`、`-0` → `0`、
  `0.1+0.2` → `0.30000000000000004` ⇒ 新增 `JsNumberNode`（`serialize` 用
  `writeRawValue(jsText())`），**`DoubleNode` 不可用**（JDK 的 `Double.toString` 给 `1.0E21`，同 #222）。
  ⚠ 新登记 **#233**：反向验证 26 处里 **4 处第一轮 GREEN**，3 处属「产物根本没进 golden」（ⓐ）
  已补测转红——倒序 `!ref` 用**内存工作簿**手写 `<dimension ref="B1:A2"/>` 造出来
  （`XLSX.write` 永远输出升序 ref ⇒ 生成器造不出，新立**纪律 11**）、`null` 入参的断言从
  「抛了点什么」收紧成 **NPE 且不是 `VectorQaTextFormatException`**（否则 V7b 会回错状态码类）、
  `zip` 支的 `n[2]<9 && n[3]<9` 上界用 Java-only 的穷举表钉住（B 段夹具都是真 xlsx/xls ⇒
  14 条首字节分支只有 2 条可达）；第 4 处（`SheetJsRange.guess` 的空表判定
  `endRow < startRow || endColumn < startColumn` 与 `endRow < 0`）给出了**等价证明**：
  两个边界都是对**同一个** `SheetJsCell.exists` 过滤集取 min/max ⇒ 非空时 min ≤ max（两支同假）、
  空集时 `start=MAX_VALUE`、`end=-1`（两支同真）⇒ 登记为 ⓒ。「跑绿先怀疑夹具」累计 72 → **75** 处。
  ⚠ 端点数仍是 **0**（要到 V7 才有）；**零新增第三方依赖**（POI 是 2D-2 已有的 `<optional>`），
  但宿主**排除 POI 时这条通道条件性 501**，且 `workbookReader` 与 `xlsxTextExtractor`
  是**两个不可互换**的覆盖点（一个给原始值 `cell.v`、一个给渲染值 `cell.w`，见
  `docs/04-integration-guide.md` §4 与 §2）
- **V3a 已交付（数值核 = `checks.js` 的纯数值那一段，又回到纯 core）**：
  `core/vectorqa/VectorQaMaths`（**384 行**：`cosineToRows` / `cosineOfRows` /
  `normalizeVector` / `quantile` / `describeSorted` / `describeValues` /
  `makeFineHistogram` / `histogramIndex` / `round4` 九个纯函数 +
  `EXACT_PAIR_LIMIT=30_000_000` / `HIST_BIN=0.02` / `HIST_BINS=100` / `FINE_BINS` /
  `FINE_SCALE` 五个常量 + `Stats`（八键）与 `FineHistogram` 两个值类型）、
  `core/vectorqa/VectorQaDataset`（**188 行**，`buildDataset`：float32 读入 →
  **float64** 归一化 → `items` / `records` / `names`，三条报错文案逐字照抄）。
  合计 **572 行新写主代码**，对应 **≈110 行 Node**（膨胀比 **5.2×**，是四批里
  最接近全域均值 2.70× 的一次——既没有第三方语义要复刻，也没有文件层要枚举）。
  对拍语料在同一个生成器里加 **F 段 55 例**（`maths`：F1 `buildDataset` 13 /
  F2 余弦 8 / F3 `normalizeVector` 5 / F4 `quantile` 7 / F5 `describe*` 9 /
  F6 `makeFineHistogram` 8 / F7 `histogramIndex` 1 / F8 `round4` 2 / F9 常量面 2），
  生成器 1730 → **2183 行**，core 那份 golden **311 → 366 例 / 186004 字节**，
  md5 `b7c384daf74fcb0955aa2c55e781773d`；**A/C/D 三段 311 例逐字未变**已用子对象比对实证
  （新旧 golden 唯一变化的顶层键是 `maths`），**server 那份 40 例 `cmp` 逐字节相同**
  （md5 仍 `ae45e633…`）；换 `--work-dir` 重跑两次 md5 相同 ⇒ **确定性已证**。
  Java 侧夹具 `VectorQaGolden` 740 → **1147 行**（机械抽取串 **19 → 32** 条：
  `checksExportsSource` 的 32 个导出名 + `exactPairLimitSource` / `histBinSource`
  两个**阈值表达式** + 九个函数各自的全函数体），另加 **2 个对拍类 / 45 个方法**
  （`VectorQaDatasetTest` 19 + `VectorQaMathsTest` 26，其中 **14 个 Java-only 断言**）。
  反向验证 **46 处 → 45 RED + 1 条可证明等价（ⓒ）**。
  ⚠ 这一批最要紧的五条口径：
  ① **入参与出参是两套数字编码**——入参走 `jsnum`（`Object.is(v,-0)?'-0':String(v)`，
  能把 `-0` 与 `0` 分开），出参走 `outnum`（普通 `String(v)`，`-0` 折成 `"0"`，
  因为 Node 那侧产物就是这么进 JSON 的）；向量行另走 `f32row`
  （**先建真 `Float32Array`** 再记下 float32 精确字面量 ⇒ Java 侧
  `(float) Double.parseDouble(s)`，绕开 double→float 的二次舍入）。
  ② **`describeToJson` 把八个键全记成字符串**（含 `count`，写成 `"0"` / `"3"`），
  而 `Stats.toJson()` 的 **API 形状**是 JSON 数字 + `NaN`/`±Infinity` → `null` +
  `-0.0` → `0` ⇒ **两套刻意分开实现**，不能合一。
  ③ **`histogramIndex` 返回 `double` 不是 `int`**（Node 那侧 `Math.min(Math.floor(x/bin), bins-1)`
  的结果直接进 JSON），上下界夹取都在 double 上做。
  ④ **范数累加先 float→double 再乘**（`double v = row[k]`），既不能用 float 累加、
  也不能换累加序；`!(n > 0)` 的**三值语义**要让 NaN 同样落「范数为 0」这条。
  ⑤ **同一段被两个测试类共享**（`maths` 的 13 例归 `VectorQaDatasetTest`、42 例归
  `VectorQaMathsTest`），而 JUnit **不保证跨类顺序** ⇒ 夹具新增
  `assertPrefixCovered(section, expected, prefixes…)` 守卫，两个类各自断言
  「我这份前缀清单恰好覆盖该段 N 例、不重不漏」，否则日后往 F 段加例会**静默漏测**。
  ⚠ 新登记 **#234 / #235 / #236**：**#234** `round4` 的「先除后舍」与「先乘后舍」在
  `|v| ≥ 1e11` 上**分叉**（200 万个随机位模式里 **29 万个反例**），生产只喂 `[-1,1]`
  所以够不到 ⇒ 属**语料盲区不是等价变异**，补一行 `-6389043493914.1875`
  （表 17 → **18 行**）后转红，「跑绿先怀疑夹具」累计 75 → **76** 处；
  **#235** `HIST_BINS` 写死 `100` 与 `(int) JsNumbers.round(2.0d/0.02d)` **可证明恒等**
  （`2/0.02` 的精确商 `99.999999999999997918`，而 `100` 附近 ulp 是 `1.42e-14`
  ⇒ 偏差 `2.08e-15 < ulp/2` ⇒ 商舍入到恰好 `100.0`；Node 侧实测 `(2/0.02)===100` 为 `true`）
  ⇒ vector-qa 系列的**第二条 ⓒ**，但变异 **2b**（`+1`）立刻红 ⇒ 这个量**是被钉住的**，
  只是「写死成同一个值」这一种改法恰好不可观测；**#236** JS 的**整数样对象键**会被提前
  并按数值升序排、Jackson 的 `ObjectNode` 保插入序 ⇒ `quantile` / `histogramIndex` /
  `round4` 三张表**必须记成 `[输入, 输出]` 数组**（新立**生成器纪律 12**）。
  ⚠ 端点数仍是 **0**（要到 V7 才有）；**零新增第三方依赖 · 纯 core · 宿主无需注册任何
  SPI 或 Bean**（`@Bean` 总数仍 **19**、Bean 覆盖点仍 **17** 个）⇒ 与 V2b 那批
  「要确认宿主有没有 POI」的运维动作**没有关系**。
  ⚠ **仍未关的一半**：`EXACT_PAIR_LIMIT` 的**近似分支本体**（`pairs > 30M` 时的抽样 +
  `makeFineHistogram` 反查）属 V3b 的 `VectorQaChecks`，V3a 只钉住了阈值表达式与
  exact 分支的数值本体（`docs/05-vector-qa-migration-plan.md` §12 R3）
- **V3b-1 已交付（前置纯函数 = `checks.js` 的等价 ID / 运行参数 / 排序判定，又回到纯 core）**：
  `core/vectorqa/VectorQaEquivalence`（**370 行**：`equivalenceIndex` / `groupOf` /
  `parseEquivalenceText` / `suggestEquivalenceByName` 四件套 + `Parsed` / `Group` / `Suggestion`
  三个值类型 + `UNKNOWN_IDS_SHOWN=20` / `UNKNOWN_IDS_MORE` / `WARNING_SINGLE_ID` 三个文案常量）、
  `core/vectorqa/VectorQaRunParams`（**327 行**：`normalizeRunParams` / `splittableColumns`
  + `RunParams`（**15 字段**）/ `Result` + `PARAM_KEYS` + 五条 `ERROR_*` 文案常量）、
  `core/vectorqa/VectorQaChecks`（**363 行**，⚠ **只落地排序判定那半边**：`AGGREGATES` /
  `STATUS_LABELS` 两个常量 + `nearestCombos` / `rankIds` / `compareFor` / `judge` / `topList`
  五个函数 + `Combo` / `Scored` / `Ranked` / `Verdict` / `TopEntry` 五个值类型；
  `runChecks` 与 `openMatrixWriter` 留给 **V3b-4**）。
  合计 **1060 行新写主代码**，对应 **≈166 行 Node**（膨胀比 **6.4×**，比 V3a 的 5.2× 略高，
  多出来的几乎全是 Javadoc 里的口径证明）。
  ⚠ **一个类拆成三个**（原计划只有 `VectorQaChecks` 一个）：1061 行的 `checks.js` 里
  「不碰数据集的前置纯函数」与「十项明细的编排」是两层完全不同的抽象，混在一个类里 Javadoc
  会互相打架 ⇒ `VectorQaEquivalence` 与 `VectorQaRunParams` 都是**原计划里没有的类**
  （`docs/05-vector-qa-migration-plan.md` §4.2 已标注）。
  对拍语料在同一个生成器里加 **G0 段 159 例**（`equivalence` **55** = `equivalenceIndex` 14 /
  `groupOf` 5 / `parseEquivalenceText` 24 / `suggestEquivalenceByName` 12；`runparams` **56** =
  `splittableColumns` 5 / `normalizeRunParams` 51；`ranking` **48** = 常量面 2 / `nearestCombos` 6 /
  `rankIds` 15 / `judge` 16 / `topList` 9），生成器 2183 → **2766 行**，core 那份 golden
  **366 → 525 例 / 322168 字节**，md5 `14dda6ef7c686920f232a1fe731225bc`；
  **既有 523 例逐字未变**已用子对象比对实证（新旧 golden 唯一变化的顶层键是 `runparams` +1 /
  `ranking` +1 / `caseCounts`，两个新增例都是反向验证逼出来的，见下面 **#242 / #243**），
  **server 那份 40 例 `cmp` 逐字节相同**（md5 仍 `ae45e633…`）；换 `--work-dir` 重跑两次
  md5 相同 ⇒ **确定性已证**。
  ⚠ **段名为什么不叫 G**：`docs/05` §7.1 的 **G 段留给 `runChecks`**（V3b-4），这一批拍的是
  `runChecks` **调用之前**就要备好的三组纯函数 ⇒ 生成器里叫 `G0-①/②/③`，golden 的顶层键
  则是三个独立段名，**三段各由一个测试类独占**（⇒ 覆盖守卫只要 `assertSectionSize` +
  `assertSectionCovered` 就够，F 段那种 `assertPrefixCovered` 只在「一段被两个类分头拍」时才需要）。
  Java 侧夹具 `VectorQaGolden` 1147 → **1644 行**（机械抽取串 **32 → 45** 条：G0 的 13 条是
  十三个函数/常量各自的**全函数体**，Node 侧改了实现而 golden 照旧绿就会**当场红**；
  server 那份仍 16 条 ⇒ 全工程合计 **61** 条），另加 **3 个对拍类 / 32 个方法 / 965 行**
  （`VectorQaEquivalenceTest` 12 + `VectorQaRunParamsTest` 8 + `VectorQaRankingTest` 12，
  其中 **17 个 Java-only 断言**，累计 **54** 个）。
  反向验证 **93 处 → 90 RED + 3 条可证明等价（ⓒ）**。
  ⚠ 这一批最要紧的六条口径（`docs/03-parity-testing.md` §3.31 逐条给了证明）：
  ① **`intIn` 与 `numIn` 对空值的处理是相反的**——`intIn` **不特判**空值 ⇒ `Number(null)` 与
  `Number('')` 都是 **0**、会真的参与范围判断；`numIn` 先把 `null` / `''` / boolean 折成 **NaN**。
  越界一律**回落默认值而不是夹取**；`minQueries` 的默认值**就是 `null`**（「不设下限」）。
  ② **`pick` 的过滤方向是「配置 → 入参」** ⇒ 产物顺序恒等于 `config.fields` 的字段序、
  与入参顺序无关（`normalizeRunParamsQueryFieldsUnsplittableTwoColumns` 那例把入参故意写成
  `["备注","答案"]`、产物必须是「答案、备注」，同时钉住报错文案里的**顿号连接符**）；
  `excludeNonIntent` 需要一个意图列，且 `0 !== false`。
  ③ **ID 平票的兜底是 UTF-16 码元序**（`String.compareTo`，**不是** `Collator`），
  且**压过** Map 的插入序；`compareFor('vote')` 的 `||` 对 **0 / -0 / NaN 都短路**
  （Java 侧必须写成 `byScore == 0 || Double.isNaN(byScore)`）；未知 `aggregate` 落到
  `votes` / `aggregateK`。
  ④ **`Array.prototype.sort` 把 NaN 比较结果当 `+0`、且是稳定排序** ⇒ 全 NaN 时保持插入序；
  `rankIds` 的 `max` / `maxJ` 在**建条目时就冻结**；`judge` 的 `rank` 从 **1** 起、
  只数**组外**条目（`!group.has(e.id)`，**不假设入参有序**）、无 `bestOther` 时**硬编码
  `correct`**、`wrong` 上会落 **NaN**（而 `-0 === 0` ⇒ 判成 `indistinguishable`）、
  `not_evaluable` 时 rank/correct/margin 全 `null` 但 **`bestOther` 照样给**；
  `topList` 的 `slice(0,-1)` 是「去掉末尾一条」。
  ⑤ **`parseEquivalenceText` 的断行是 `/\r?\n/`**（裸 `\r` 是**分隔符**不是断行）、
  假值文本折成 `''`、JS 的 `split` **保留尾部空串** ⇒ Java 侧必须 `Pattern.split(s, -1)`；
  未知 ID 的告警是**聚合成一行、追加在最后**，最多显示 **20** 个再补 `' …'`。
  ⑥ **`equivalenceIndex` 的同组成员共享同一个 `Set`**（改一个等于改全组）、且**成员序 ≠ 键序**；
  `suggestEquivalenceByName` 用 **JS 宽空白集** trim（⇒ 复用 `JsonValues.isJsWhitespace`，
  这也是本轮**唯一的跨面改动**：把它从包私有改成 `public`，口径见台账 #148）、
  `sameName` 数的是**组数**、重复项**不去重**。
  ⚠ 新登记 **#237–#244**：**#237** `knownIds` 是**三态**（`undefined` = 不校验 /
  `new Set(null)` 在 JS 里等于**空集合**、照样检查 / 非空 = 正常）⇒ 生成器的包装不能把它
  折叠成两态，否则用例名与 golden **正好相反**；**#238** `numIn(-0, …)` **原样返回 `-0`**，
  而 `JSON.stringify(-0)` 是 `"0"` ⇒ **入参侧也丢符号位**（F 段只在产物侧处理过），
  新增 `@-0` 哨兵；**#239** `rankIdsIdTieBreakOverridesInsertionOrder` 原本是**空转用例**
  （插入序与 ID 序恰好同向 ⇒ 变异 C12 会照样绿），把两者调成**反向**才钉住；
  **#240** Java 的**条件表达式会拆箱另一个分支** ⇒ `intIn` 写成 `isOk ? (int) n : fallback`
  时类型是 `int`，而 `minQueries` 的默认值恰恰是 `null` ⇒ 越界那一支直接 **NPE**
  （Node 侧看不见这个问题，`undefined` 不参与装箱）；**#241** `revive()` **必须递归**
  （`@-0` 出现在 `raw.pairLowMarginPct`、`@undefined` 出现在 `config.fields` 的**里层**）；
  **#242 / #243** 是**语料缺口**——`R23`（顿号连接符）原先只有**单列**用例 ⇒ 连接符压根不出现、
  `C17`（`judge` 的 `!group.has` 过滤）既有用例喂的是**降序**输入 ⇒ 过滤条件不可观测
  （而 `judge` 在 Java 侧是 `public`，`rankIds` 的产物有序**不是它的契约**），
  各补 1 例 golden 后转红，「跑绿先怀疑夹具」累计 76 → **80** 处；
  **#244** 是**变异体自己的质量问题**：`E01` 把 `null` 兜底换成 `List.of(List.of())`
  （一个**空组** ⇒ 三个内层循环全跑零次 ⇒ 与「直接返回空索引」**可证明恒等**，等于没测）、
  `C05` 写成 `new LinkedHashSet<>(…)` 而 `VectorQaChecks` **没有 import** ⇒ 编译不过（`ran=0`）
  ⇒ 两条修好重跑后都 RED，并**新立反向验证纪律 3**：**变异体跑绿时先怀疑变异体**，
  其次才怀疑语料（判据是 `ran` 必须 > 0、且变异必须**可观测**）；`--preflight`
  只查锚点唯一性，**查不出这两类**。
  3 条 ⓒ 各带「按产物证明恒等」的书面判据：`E10`（`split(s,-1)` → `split(s)`：limit 0 只丢
  **尾部**空串，而空行走 `continue`（不建组、不告警）且不影响前面的下标 ⇒ 不可观测，
  已实测 `split("a\n\n",0).length` 是 `1` 而 `-1` 是 `3`）、`R13`（聚合的严格相等 → 真值判断：
  没有非文本节点的 `jsString` 能等于 `max` / `topkMean` / `vote`，而 `AGGREGATES` 里的文本成员
  **没有一个是假值**）、`R28`（`isJsObject` 去掉数组分支：`source` 只经 `.get(String)` 读，
  而 **`ArrayNode.get(String)` 与 `MissingNode.get(String)` 都返回 `null`**，
  已用 jackson 2.17.2 实测）。
  ⚠ 端点数仍是 **0**（要到 V7 才有）；**零新增第三方依赖 · 纯 core · 宿主无需注册任何
  SPI 或 Bean**（`@Bean` 总数仍 **19**、Bean 覆盖点仍 **17** 个）⇒ 与 V2b 那批
  「要确认宿主有没有 POI」的运维动作**没有关系**。
  ⚠ **仍未关的一半**：红线第 8 条的 `EXACT_PAIR_LIMIT` **近似分支本体**（`pairs > 30M` 时的
  抽样 + `makeFineHistogram` 反查）留 **V3b-4** 的 `runChecks`
  （`docs/05-vector-qa-migration-plan.md` §12 R3，⚠ 这是**唯一**还开着的 R 项）；
  红线第 **6** 条与第 **9** 条已在本轮**转 ✅**、第 **18** 条**已落地** ⇒ 🟡 只剩第 8 条
- **V3b-2 已交付（文本体检 = `checks.js` 的 `textChecks` + `PLACEHOLDER_RE`，第三次连续纯 core）**：
  范围是整个 `checks.js` 里**最小的一个函数**——`textChecks`（`:900–:976`，77 行）加 `:27`
  那一行 `PLACEHOLDER_RE`，合计 **≈78 行 Node** ⇒ Java 侧
  `core/vectorqa/VectorQaTextChecks`（**420 行**：`textChecks` 一个入口 + `Result` / `Summary` /
  `MissingRow` / `MissingCount` / `ThinRow` / `ThinSummary` / `PlaceholderRow` / `PlaceholderSummary`
  八个 record + `shortLabel` + `REASON_*` / `LABEL_*` 七个文案常量 +
  `histogram` / `nameOrEmpty` / `histogramNode` 三个 `private static`——⚠ 这三个在 Node 侧
  是**内嵌在 `textChecks` 里**的闭包，不是独立函数）
  加**共享工具类** `core/json/JsObjectKeys`（**118 行**：`order(Collection)` / `order(Map)` /
  `isArrayIndex` / `MAX_ARRAY_INDEX`）。
  合计 **538 行新写主代码**，膨胀比 **≈6.9×**——**六批里最高的一次**（V3a 5.2× / V3b-1 6.4×），
  原因不是逻辑复杂，而是它是 `checks.js` 里**键序最脏**的一个函数：
  `summary.fieldMissing` 与 `summary.textCountByKind` 两个对象的键来自**用户数据**
  （表格列名 / 类型名，叫 `0` / `10` / `2024` 都完全可能），于是 JS 的 own-property 枚举顺序
  （`OrdinaryOwnPropertyKeys`：整数样键提到最前 + 数值升序，其余按插入序）第一次成为
  **产物的一部分** ⇒ 必须有一个类把它算出来。
  ⚠ **`JsObjectKeys` 不属于 vector-qa**（落在 `core/json/`，与 `JsNumberNode` / `JsUtf8` 同族），
  是本轮**唯一的跨面新增**；下一个需要「JS 对象键序」的地方应当**直接复用**它，不要再写一份
  （`docs/04-integration-guide.md` 已转告维护者）。
  对拍语料在同一个生成器里加 **I 段 57 例**（占位词 **11** + `textChecks` **46**；按内部关注点分是
  fieldMissing **12** / thin **23** / placeholder **11** / histogram **8** / shape **3**，
  **没有 `throws` 用例**），生成器 2766 → **3342 行**，core 那份 golden
  **525 → 582 例 / 468743 字节**，md5 `6580f4fba0b1d5ea3e1fc21411671cb8`；
  **既有 525 例逐字未变**已用子对象比对实证（新旧 golden 相比，既有顶层键里**只有 `caseCounts`
  变了**，新增的三个顶层键是 `textchecks` / `placeholderReSource` / `textChecksSource`，
  **没有任何既有用例被修改或删除**），**server 那份 40 例 `cmp` 逐字节相同**
  （md5 仍 `ae45e633…`）；换 `--work-dir` 连跑三次（`/tmp/gb-vq-n3` / `n4` / `gb-vq-doc`）
  两份产物都 `cmp` 相同 ⇒ **确定性已证**。
  ⚠ **段名为什么是 I 而不是 H**：`docs/05` §7.1 的段号一路排下来，**G** 留给 `runChecks`（V3b-4）、
  **H** 留给 `buildPairs`（V3b-3）、**K** 留给 CSV 导出（V3b-5）⇒ 夹在中间的 `textChecks` 拿 **I**。
  与 G0 段（三个顶层键、三个测试类分头拍）不同，I 段是**一个**顶层键、由**一个**测试类
  `VectorQaTextChecksTest`（**507 行 / 13 个方法**：5 个按 golden 分组 + **8 个 Java-only**）独占
  ⇒ 覆盖守卫用 `assertSectionSize` + `assertSectionCovered` 就够。
  ⚠ I 段的**入参还原缝**（`records()` / `run()` / `project()` / `keys()` / `pairs()` / `strings()`）
  是**测试类本地**的，没有进 `VectorQaGolden`——因为它们要还原的是「原始 config / 原始 raw」
  这两条**现场归一**的入口，与共享夹具无关。
  Java 侧夹具 `VectorQaGolden` 1644 → **1769 行**（机械抽取串 **45 → 47** 条：I 段的 2 条是
  `PLACEHOLDER_RE` 那一行**正则原文**与 `textChecks` 的**全函数体**，Node 侧改了实现而 golden
  照旧绿就会**当场红**；server 那份仍 16 条 ⇒ 全工程合计 **63** 条），
  测试面累计到 **168 个类 / 1651 例**（core 126 / 1287 + server 42 / 364）。
  反向验证 **57 处 → 56 RED + 1 条可证明等价（ⓒ）**，累计 **249 → 306** 处。
  ⚠ 新登记 **#245–#248**，其中 **#245 是本轮最要紧的一条**：**生成器的 I 段夹具「没展开」**
  ⇒ `rec()` 把 `placeholders` 原样当 `[column, value]` 二元数组写进 `args`，而 Node 的
  `textChecks` 读的是 `p.column` / `p.value` ⇒ 两个都是 `undefined`，而
  **`JSON.stringify` 对「值为 `undefined` 的键」的处理是整键删除**（不是写成 `null`）
  ⇒ `thin` 行只写出 5 个键，golden **自洽且可复算**、漂移门禁 **23/23 全绿**，
  而 Java 侧照 Node 源码老老实实写了 7 个键 ⇒ **红的是 Java、错的是夹具**。
  这比 #221 / #237 更隐蔽（那两条至少有一处看得出来），**两侧都看不出来**，
  只有把 Java 实现与 Node 源码逐行对读才撞得到。修法是展开成 `{column, value}` +
  新增**递归**的 `assertNoUndefined(value, path)` 守卫，并**新立生成器纪律 13**：
  **编码后的产物必须递归断言「没有 `undefined`」**（显式 `null` 要照原样通过，
  `thinNullPlaceholdersTreatedAsEmpty` 钉的正是 Node 的 `|| []` 兜底）。
  ⚠ 推论要转告维护者：**门禁绿 ≠ 语料对**，它只证「可复算」，不证「语义是我以为的那个」。
  **#246 / #247** 是两处**语料缺口**（「跑绿先怀疑夹具」累计 80 → **82** 处）：
  `kindOf` 的「后写胜」**只经占位词行**可观测，而原先那条重复列名用例里没有占位词 ⇒
  改成 `putIfAbsent` 照样全绿；「UTF-16 码元 vs 码点」的门槛原先是 `minTextLength: 3`、
  而那条文本码元数 2 / 码点数 1 ⇒ **两种算法都满足 `< 3`**，改用 `codePointCount` 照样全绿
  （⚠ 一般化判据：**要区分两种度量，门槛必须落在两个度量值之间**）。
  **#248** 是**变异体自己的质量问题**（沿用 #244 立的**反向验证纪律 3**）：
  `T04` 直接交换两层循环会让 `field` 出作用域、**编译不过**（`ran=0` ⇒ 无效变异，
  不是「没测到」），改写成「记录优先 + 另用一张 tally 累加汇总」才成为可观测变异；
  `T38`（`kinds` 不去重）跑绿但**不是**语料缺口——重复键 `put` 用**完全相同的值**覆盖、
  `LinkedHashMap` 保留首次插入位置，Node 的 `byKind[k] = …` 同理 ⇒ **按产物可证明恒等**
  （差别只是 O(n²) → O(n)），登记为 ⓒ。
  ⚠ 这一批最要紧的六条口径（`docs/03-parity-testing.md` §3.32 逐条给了证明，共 **21** 条）：
  ① **`fieldMissing` 的行序是字段优先**（外层 `config.fields`、内层 records）⇒ 同一列的缺失行
  连在一起；翻成记录优先，`summary` 的**值**一模一样、只有**行序**变。
  ② **「缺失」的判据是真值而不是「键不存在」**：`fieldCounts[col]` 是 `0` 也算缺失、
  **负数算有**；`fieldCounts` 为 `null` 走 `|| {}` ⇒ 整条记录全算缺失。
  ③ **`otherTexts` 数的是 `rec.texts.length`（全部文本条数）**，名字里的 "other" 是**误导**，
  照名字直译成「除本列以外」就错；`missingWithContent` 的门槛是 `!== 0`。
  ④ **`kindOf` 是后写胜**（`put` 而不是 `putIfAbsent`），且**只经占位词行**可观测
  （`short` / `same_as_name` 行用的是文本自带的 `t.kind`）⇒ **两个 kind 来源在同一个产物里并存**。
  ⑤ **长度是 UTF-16 码元数**（`String.length()`）、判据是**严格 `<`** ⇒ 代理对算 2；
  `reasonLabel` 的 `少于 N 字` 是**模板串**，`N` 取 `params.minTextLength`（写死成「少于 8 字」就红）。
  ⑥ **命中列取 `t.fields` 里的第一个命中项**（`break`），且按 **`t.fields` 的顺序**找、
  **不是** config 顺序；一个都不命中或 `fields` 为空数组 ⇒ **整条跳过**、不产行。
  ⚠ 另有两处 Java 侧特有的坑：**`short` 是 Java 保留字** ⇒ record 组件写成 `shortRows`，
  但 `toJson()` 的键必须是 `short`（组件名泄漏到 JSON 就红）；**`records == null` 抛 NPE**
  （Node 侧是 `TypeError`，消息文本不跨语言 ⇒ 不入 golden，由 Java-only 断言
  `nullRecordsThrowsLikeNode` 钉住）。
  ⚠ 端点数仍是 **0**（要到 V7 才有）；**零新增第三方依赖 · 纯 core · 宿主无需注册任何
  SPI 或 Bean**（`@Bean` 总数仍 **19**、Bean 覆盖点仍 **17** 个）。
  ⚠ **仍未关的一半**：红线第 8 条的 `EXACT_PAIR_LIMIT` **近似分支本体**照旧留 **V3b-4** 的
  `runChecks`（`docs/05-vector-qa-migration-plan.md` §12 R3，仍是**唯一**开着的 R 项）；
  V3b-2 的 `textChecks` **不新增红线**，只是给第 **18** 条又加了一处钉子——
  `args` 里只出现**原始** `config` 与 `raw`、两侧都在现场归一 ⇒ `thinFields` 缺省
  （= 所有 `!asQuery` 的列）与 `minTextLength` 越界回落（缺省 8）被 I 段 57 例**顺带**再钉一次。
- **V3b-3 已交付（易混淆 ID 对与判定汇总 = `checks.js` 的七个函数 + 九组常量，第四次连续纯 core）**：
  范围是 `checks.js` 里**产物最密**的一块——`buildPairs`（`:669–:806`，138 行）/
  `summarizeJudged`（`:809`）/ `byIdAccuracy`（`:831`）/ `idTierOf`（`:853`）/
  `idTierLabel`（`:860`）/ `idHealth`（`:868`）/ `wrongByRank`（`:890`）七个函数，
  加 `:29–:47` 的九组常量（`TIERS` / `TIER_LABELS` / `DIAGNOSES` / `EVIDENCE_TYPES` /
  `EVIDENCE_LABELS` / `MAX_EVIDENCE` / `SHARED_TEXT_MIN_IDS` / `ID_TIERS` / `MAX_CONFUSED_WITH`），
  合计 **≈237 行 Node** ⇒ Java 侧 `core/vectorqa/VectorQaPairs`（**1399 行**：七个函数 +
  **十六个 record**（`LooRow` 21 键 / `PairRow` 18 键 / `Evidence` 12 键 / `PairSide` 4 键 /
  `SharedText` 5 键 / `Conflict` 3 键 / `PairsSummary` 10 键 / `Pairs` / `JudgedSummary` /
  `WrongByRank` / `IdAccuracy` / `ConfusedWith` / `IdHealthRow` / `IdTiers` / `IdHealth` /
  `Diagnosis`）+ **六个私有件**（`PairState` / `IdenticalEntry` / `RawEvidence` / `SideStats` /
  `Sortable` / `ConflictTally`）+ **四个比较器**（`EVIDENCE_ORDER` / `ROW_ORDER` /
  `BY_ID_ORDER` / `HEALTH_ORDER`）+ `Judged` / `Identified` **两个鸭子类型接口**）。
  膨胀比 **≈5.9×**（V3a 5.2× / V3b-1 6.4× / V3b-2 6.9×）——比上一批**低**，
  因为 V3b-2 那笔「为键序新建通用件」的一次性开销这批**压根没用到**
  （H 段「键来自用户数据」的容器在 Node 侧**全是 `Map`**、恒插入序，唯一的普通对象
  `idHealth().tiers` 键来自**常量** `ID_TIERS` ⇒ 全用 `LinkedHashMap` 就够，
  ⚠ 这与 `docs/05` §4.2 原先「V3b-3 会复用 `JsObjectKeys`」的预期**相反**，已在 `docs/05` 更正）。
  ⚠ **本批唯一的跨面改动**：把 `VectorQaMaths.describeValues` 的排序核**提成公共 API**
  `sortValues(double[])`（384 → **399 行**，`describeValues` 改为委托它）。
  为什么必须共享：Node 侧 `buildPairs` 的 `correctMargins.sort()` 与 `runChecks` 的
  `interVals.sort()` 都是 `Float64Array.prototype.sort`（**数值序**，红线 #5）⇒
  V3b-4 直接复用同一处实现，不许再抄一遍。
  对拍语料在同一个生成器里加 **H 段 95 例**（constants **4** + `summarizeJudged` **8** +
  `wrongByRank` **4** + `byIdAccuracy` **11** + `idTierOf` **3** + `idTierLabel` **3** +
  `idHealth` **13** + `buildPairs` **49**，其中 **2 条是 `throws` 用例**），
  生成器 3342 → **4272 行**（**十七个顶层段**），core 那份 golden
  **582 → 677 例 / 654185 字节**，md5 `dbc81c54d620ea9c70ea0a9d5e3b4379`；
  **既有 582 例逐字未变**已用子对象比对实证（`existing pairs changed: 0 of 86`；
  既有顶层键里**只有 `caseCounts` 变了**，新增的是 `pairs` 与 H 段的 **16 条** `*Source`），
  **server 那份 40 例 / 28940 字节 `cmp` 逐字节相同**（md5 仍 `ae45e633…`、机械抽取串仍 16 条）；
  换 `--work-dir` 连跑三次（`/tmp/gb-vq-h5` / `h6` / `h7`）两份产物都 `cmp` 相同 ⇒
  **确定性已证**（`h6` 是落库版）。机械抽取串 core **47 → 63** 条（全工程 **63 → 79** 条）：
  九个常量各一条 + 七个函数各一条**全函数体**。
  ⚠ **段名为什么是 H**：`docs/05` §7.1 一路排下来，**G** 留给 `runChecks`（V3b-4）、
  **K** 留给 CSV 导出（V3b-5）⇒ `buildPairs` 家族拿回它原本预留的 **H**。
  ⚠ **H 段的五条编码口径**（与 I 段不同）：① **产物不编码、直接逐字全比**
  （没有 `-0` / `NaN` / `undefined` 需要哨兵 ⇒ 既不用 `jsnum` 也不用 `outnum`；
  这样才能照到「`_sort` 排完就 `delete`」「`aPairs` / `bPairs` 事后**回填原位**」
  「`topkHits` 是**夹在中间**的条件键」三件事）；② **入参记投影**——`buildPairs` 只读留一法行的
  **12** 个键、只读 `items` 的 **3** 个键 ⇒ golden 只记这些，其余 9 个键由
  `VectorQaPairsTest.looRows()` / `items()` **本地**补齐（与 I 段同一手法，不进 `VectorQaGolden`）；
  ③ **params 现场归一**（两侧都调 `normalizeRunParams(…, "check")` ⇒ 走**同一条**入口）；
  ④ **常量面也出 golden**（4 例，因为前端直接渲染 `DIAGNOSES` 的 `label` + `action`）；
  ⑤ `low` 是**模板串**（`准确率低于 N%`，内插走 **JS 数字串**：`1e21` → `1e+21`、
  `0.1 + 0.2` → `0.30000000000000004`，**不是** `Double.toString`）。
  Java 侧夹具 `VectorQaGolden` 1769 → **2137 行**，新增 `pairRows()` / `evidences()` /
  `sharedRows()` / `looRows()` / `judged()` / `identified()` / `idAccuracy()` / `idTiers()` /
  `conflictTally()` 等还原接缝，`assertTotal` 守住 `total == 十七段之和 == 677`；
  新测试类 `VectorQaPairsTest`（**756 行 / 19 个方法**：8 个按 golden 分组 + **11 个 Java-only**，
  八份**显式用例清单**合起来恰好 95、不重不漏）。
  **反向验证 96 处 → 92 RED + 4 条可证明等价（ⓒ）**（`--preflight` 前后都是 **BAD 0 / 96**、
  INVALID 0）：变异体分布是刻意的——`buildPairs` **52** 条（P01–P52）/ `summarizeJudged` **6** /
  `wrongByRank` **4** / `byIdAccuracy` **10** / `idTierOf`+`idTierLabel` **6** / `idHealth` **12** /
  序列化缝 **6**（J01–J06）；九组常量**不单独变异**（改一个字就会被 4 例 `constants`
  与 63 条机械抽取串同时抓红）。第一轮 **83 RED + 13 GREEN**，其中
  **9 处是夹具缺口**（台账 **#251**：P08 `sharedRows` 的 text 平票 / P20 `mutual` 被 `rateHit`
  掩盖 / P26 `heavier` 前两级符号总一致 / P32 证据 `null` margin 需「一条 null 一条有值」/
  P40 `kinds` 需 ≥2 元素才分得开 `join("/")` 与 `[0]` / P45 `_sort[2]` 需前两位打平 /
  P46 `_sort[4]` 需前四位打平 / P51 `lowMarginMax` 需 >4 位小数 / H05 `confused` 插入序需
  **不是** ID 升序）⇒ **补 9 例语料后全部转红**；
  4 条 ⓒ 都给了「按产物证明」的判据（**P03** 单 ID 恒在自己的等价组里 ⇒ `ids.size() < 2`
  那道闸永远轮不到、**P19** `x.problems &&` 冗余（problems 0 ⇒ rate 0，而 `pairWrongRatePct`
  下界 1 ⇒ `0 >= 0.01` 本来就假）、**P37** conflict key `(ka,kb)`→`(kb,ka)` 的 swap 是**双射**
  ⇒ 分块与插入序都不变、tally 内容恒取首条的 `(ka,kb)`、**B02** `topK != 0 &&` 只影响
  被丢弃的 `tally.topkHits`）。
  ⚠ **本批抓出一条真实移植缺陷 #250——这是本工程第一次「Java 侧先红、golden 是对的」**：
  `ConflictTally` 的构造器一度把 `count` 初始化成 **1**，而循环里又无条件 `tally.count++`
  ⇒ 冲突列每种组合**整体多 1**（Node 是 `{count: 0}` 后 `c.count++`，新建与命中**同一条**自增）。
  第一例 `buildPairsIdenticalTwoIds` 就抓红（期望 1、实得 2）。⚠ 它是**保序缺陷**：
  只在「同一种 kind 组合出现 ≥2 次」时显形，而**只有逐字全比才抓得住**——
  H 段的编码纪律 1（产物不编码）因此不是洁癖，是这条缺陷的**唯一**看守。
  ⚠ 另新登记 **#249**（隐式前置条件）：`bestOtherId` **非空**时 `bestOtherKinds` **必须**非 `null`，
  否则 Node 在 `checks.js:765` 的 `ka.join("/")` 抛 `TypeError`、Java 的 `String.join` 抛 **NPE**
  ⇒ **这是预期行为，不许兜**（兜了就与 Node 分叉，还会把「上游漏填 kinds」这个真 bug 藏起来）；
  生成器的 `loo()` 让 `bestOtherKinds` 的缺省**跟着** `bestOtherId` 走，
  否则首跑 **19/40** 全抛。⚠ `idTierOf` / `idTierLabel` 在 Node 侧**没有** `module.exports`
  ⇒ 用例求值走生成器的 `__private` 补丁，Java 无模块作用域 ⇒ 只能取 `public`。
  ⚠ 端点数仍是 **0**（要到 V7 才有）；**零新增第三方依赖 · 纯 core · 宿主无需注册任何
  SPI 或 Bean**（`@Bean` 总数仍 **19**、Bean 覆盖点仍 **17** 个、无条件 501 仍 **0**、
  `/api/vector-qa/**` 仍 **404**）。`mvn -B test` **BUILD SUCCESS**：core **127** 类 / **1306** 例
  + server 42 类 / 364 例 = **169 类 / 1670 例**（净增 **1 类 / 19 例**，全在 core）；
  语料漂移门禁 `bash parity/verify-goldens.sh` → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**。
  ⚠ **仍未关的一半**：红线第 8 条的 `EXACT_PAIR_LIMIT` **近似分支本体**照旧留 **V3b-4** 的
  `runChecks`（`docs/05-vector-qa-migration-plan.md` §12 R3，仍是**唯一**开着的 R 项，
  V3b-3 也没触及它）；V3b-3 的 `buildPairs` 家族**不新增红线**，只是给第 **5** / **6** / **18**
  条各加了一处钉子——`sortValues` 承接 `Float64Array.sort` 的数值序、`summary` 里**只有**
  `lowMarginMax` 过 `round4`（两个 pct **原样回显**）、`pairWrongRatePct` 缺省 **50**（`[1,100]`）
  而 `pairLowMarginPct` 缺省 **5** 且区间是 **`[0,50]`** 而不是 `[0,100]`。

- **V3b-4 已交付（库内质检主体 = `checks.js` 的 `runChecks` + `openMatrixWriter` + 两行分级常量，第五次连续纯 core）**：
  `checks.js:371–:658` 的 `runChecks`（**288 行**，十项明细一次算完）+ `:347–:361` 的
  `openMatrixWriter`（**模块私有**）+ `:47–:48` 的 `SEVERITIES` / `SEVERITY_LABELS`，
  合计 **≈300 行 Node** ⇒ Java 侧 `core/vectorqa/VectorQaChecks`（363 → **1390 行**）
  + 两个新类 `VectorQaMatrixWriter`（**157 行**）与 `VectorQaCsvExport`（**45 行**，本批只装
  `csvCell`，十一张导出表与 `toCsv` 留 V3b-5），合计 **1229 行新写主代码**、膨胀比 **≈4.1×**
  （比 V3b-3 的 5.9× 低：`runChecks` 大量复用 F / G0 / H 三段已落地的数值核与判定函数）。
  `runChecks` 开了**三个重载**：两参（`Opts.EMPTY`）/ 四参 / **五参带 `exactPairLimit`**
  ——第五参是**只为对拍开的缝**，生产路径恒传 `VectorQaMaths.EXACT_PAIR_LIMIT`（30M）。
  **G 段 32 例** golden 0 diff（常量面 1 / `openMatrixWriter` 6 / 全量产物 5 / `pick` 投影 17 /
  `keys` 投影 1 / 自定义投影 2；生成器 4272 → **4719 行**、**十八个顶层段**，core golden
  **677 → 709 例 / 855123 字节**，md5 `029ce51d5ede617a50ed8a6904065a14`；首跑是 704 例，
  补完反向验证的夹具缺口后 **+5 例**，子对象比对实证**既有 704 例逐字未变**
  （`changed 0 / added 5`）、67 个机械抽取串**一个未变**、**server 那份 40 例 `cmp`
  逐字节相同**）+ 夹具 `VectorQaGolden` 2137 → **2469 行**（机械抽取串 core **63 → 67** 条、
  全工程 **79 → 83** 条）+ 1 个测试类 `VectorQaChecksRunTest`（**564 行 / 20 个方法**，
  含 **13 个 Java-only 断言**）+ 1 个投影解析器 `JsonPaths`（**72 行**，与生成器那个
  `resolve` 同语义：`a.b[0].c`，每例**只能有 `pick` 与 `keys` 之一**）。
  ⚠ **红线第 8 条（`EXACT_PAIR_LIMIT` 的近似降级分支本体）在这一批关闭**：30M 的阈值造不出
  真语料 ⇒ 生成器把 `checks.js` **再复制一份**、只把 `const EXACT_PAIR_LIMIT = 30_000_000;`
  换成 **3** 后 require 副本（`checksWithLimit(limit)`，写盘前先 `includes` 断言、替换没命中
  就红），Java 侧走五参重载 ⇒ **精确与近似两条分支都真跑过**，
  `docs/05-vector-qa-migration-plan.md` §12 的 **R3 翻 ✅**、20 条红线里再没有开着的 R 项。
  ⚠ 本批抓出一条**真实移植缺陷 #252**：相似度矩阵的前两行表头写了**三个**前导逗号，而 Node 是
  `['', '', …].join(',')` ⇒ **只有两个**（**Java 侧先红、golden 是对的**）。
  另有**七条口径**只有逐字全比才抓得住（详见目录树里 `VectorQaChecks` 那一段与
  `docs/02-api-contract.md` §7.5）：`s > null` 折成 `s > 0`、`kindOf` 空串退回列名、
  `rate` / `belowMin` 的 **JS 真值判据**、分级用 `round4` **之后**的 gap 且两级三元链都是 `>=`、
  排序比较器必须 `jsCompare`（NaN 当 0）而**不是** `Double.compare`、`looWrong` 是**三态**、
  `summary.pairs.ids` 在**最前**而 `outliers` 的三个派生键恒在**最后**。
  **反向验证 74 处 → 70 RED + 4 条可证明等价（ⓒ）**：第一轮 61 RED + 13 GREEN，13 条 GREEN
  分三类——**4 条可证明等价**（`kindOf` 在 `normalizeConfig` 之后永不为空串、分布循环的
  `j == i` 立刻被「同 ID 跳过」那条 `continue` 吃掉、`buildDataset` 对零范数**直接抛错**
  ⇒ 余弦恒有限 ⇒ 比较器拿不到 NaN、`names` 由 `rec.name || ''` 建 ⇒ 永不为 null）、
  **1 条编码盲区**（`rate` 的零除保护：`JSON.stringify(NaN)` 与 `Json.jsNumber(NaN)`
  **都折成 `null`** ⇒ golden 逐字比分不出 `null` 与 `NaN`，改由 Java-only 断言直接钉
  `NearestSummary.rate() == null`）、**8 条夹具缺口**（补 **5 例**语料：C2 一份钉掉 4 条
  ——重复文本表 `ids` 去重 / 按 `idCount` 降序 / `below_min` 的 `<` 边界 / 零条目记录让
  `idsWithContent` 与 `ids` 分家；C3 两份钉掉「`intra.median` 为 null 时折成 0」与
  「`exactPairLimit` **恰等于** `interCount` 仍走精确」；C4 钉同 ID 两条候选**等分**时保留
  先扫到的那条；C5 把 `outlierStrongGap` 抬到 **1** 再让 `gap` 恰好等于 1 ⇒ 分级链两级 `>=`
  与 `>` 分家）⇒ 补完重跑 **RED 9 / 13**、9 条全部转红，累计反向验证 **402 → 476 处**。
  ⚠ 这四份补强语料**刻意不去动综合语料 C1**（C1 被 17 条用例共用，改一个向量会让十几例的
  期望值一起漂、看不出到底关掉了哪条变异体）。
  ⚠ 端点数仍是 **0**（要到 V7 才有）；**零新增第三方依赖 · 纯 core · 宿主无需注册任何
  SPI 或 Bean**（`@Bean` 总数仍 **19**、Bean 覆盖点仍 **17** 个、无条件 501 仍 **0**、
  `/api/vector-qa/**` 仍 **404**）。`mvn -B test` **BUILD SUCCESS**：core **128** 类 / **1326** 例
  + server 42 类 / 364 例 = **170 类 / 1690 例**（净增 **1 类 / 20 例**，全在 core）；
  语料漂移门禁 `bash parity/verify-goldens.sh` → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**。

- **V3b-5 已交付（CSV 导出面 = `checks.js:975–:1026`，第六次连续纯 core，而且是「零新类」的一批）**：
  `pct`（`:975`）/ `directionText`（`:977–:983`）/ `conflictText`（`:985–:988`）/
  `evidenceText`（`:991–:995`）/ `BY_ID_COLUMNS`（`:997–:998`，**10 列**）/
  `DETAIL_COLUMNS`（`:999–:1020`，**11 张表 / 101 列**）/ `toCsv`（`:1022–:1026`），
  合计 **只有 52 行 Node**（46 代码 + 3 注释 + 3 空行）⇒ Java 侧**主类零新增**，只把 V3b-4 建的
  `core/vectorqa/VectorQaCsvExport` 从 **45 行**扩到 **668 行**（新写 **623** 行、膨胀比 **≈12.0×**，
  是**分母有意义**的批次里最高的一次；⚠ 类名不能改成 `VectorQaCsv`——那个名字 V2a 已用于
  **读入**方向的 `readCsv`，语义相反）。列定义表在 Java 侧是 `Column` record 的显式 `List`
  （`plain` / `getter` 两个工厂 + `hasGetter`，对应 Node 的 `c.length > 2`），
  `looById` 用 `lift(BY_ID_COLUMNS)` **抬上来**而不是抄第二份。
  **K 段 30 例** golden 0 diff（列定义面 5 / `pct` 1 / `directionText` 2 / `conflictText` 2 /
  `evidenceText` 2 / `toCsv` 3 / **十一张明细表 15**；生成器 4719 → **5118 行**、
  **十九个顶层段**，core golden **709 → 739 例 / 950116 字节**，md5
  `41c71c3d0793e9a458e24a5b4c9fac50`；子对象比对实证**既有 709 例逐字未变**——既有顶层键里
  **只有 `caseCounts` 变了**，新增顶层键 = **7 个 `*Source`** + `csvexport`；机械抽取串
  core **67 → 74** 条 / 全工程 **83 → 90** 条、**server 那份 40 例 `cmp` 逐字节相同**）
  + 夹具 `VectorQaGolden` 2469 → **2566 行** + 1 个测试类 `VectorQaCsvExportTest`
  （**746 行 / 21 个方法**，含 **8 个 Java-only 断言**，Java-only 累计 **86 → 94**）。
  ⚠ **红线第 10 条（CSV 的 BOM+CRLF）与第 11 条（`DETAIL_COLUMNS` 的 11 张表 / 101 列）在这一批
  关闭** ⇒ 20 条红线里只剩 **17 / 19 / 20** 三条属 V7，外加第 **12** 条的「矩阵生成条件
  三值逻辑」那一半（也属 V7）。
  ⚠ **`checks.js` 到此整文件清零**：账面 1061 − V3a 的 110 − V3b-1 的 166 − V3b-2 的 78 −
  V3b-3 的 237 − V3b-4 的 300 − **V3b-5 的 52** = **118**，而这 118 行 = `module.exports`
  （`:1028–:1061`，34 行，已作为 `checksExportsSource` 机械抽取进 golden）+ 注释 + 空行
  ⇒ **没有一行是待移植的代码**（`docs/05` §8.1 那笔「剩 ≈170 行」的账面余额已据实修正）。
  ⚠ 本批抓出**六处文档的「十张」错误**（真实是 **11 张**，根因是 `BY_ID_COLUMNS` 的 **10 列**
  被混成了表数，台账 **#254**），并新立**生成器纪律 14**（CSV 面的值必须编成
  `[类型标签, 字面量]` 二元组，否则 `undefined` / `null` / `''` / `0` / `'0'` / `-0` / `NaN`
  会**撞车**，**#255**）。
  另有**七条口径**只有逐字全比才抓得住（详见目录树里 `VectorQaCsvExport` 那一段与
  `docs/03-parity-testing.md` §3.35）：**11 张 / 101 列**不是十张、`pct` 折的是**空串**而
  **不是** `null` 且非空值**原样返回**（数字仍是数字）、`conflictText` **长度 1 走另一支**
  （不带「（N 组）」）而长度 **0** 是**空串**（不是 `无`）、`evidenceText` **两种格式**
  （`identical` 用中文冒号 + `kinds.join("/")` + **不出现得分**；其余是
  `[typeLabel·column] …（ownScore vs otherScore）`，`column` 走**真值**判断、得分是
  **模板插值** ⇒ `null` 写字面量 `null`）、`toCsv` 的 BOM **只在开头一次** + 行尾**恒 CRLF**
  （最后一行也有 ⇒ CRLF 数 == `rows + 1`）+ 表头取 `label` 且**照样过 `csvCell`**、
  `get ? get(r) : r[key]`（getter 非空时同名字段**整个被忽略**，同表允许**重复 key**）、
  `looById` 的 `...BY_ID_COLUMNS` **展开** + `BY_ID_COLUMNS` 的**真共享**。
  **反向验证 89 处 → 86 RED + 3 条可证明等价（ⓒ）**：第一轮 85 RED + 4 GREEN，4 条 GREEN
  分两类——**3 条可证明等价**（N01 / N02 的两处 `pct` 在 CSV 路径上**冗余**：`csvCell(null)`
  与 `csvCell('')` **都给空串**；I02 的 `topk[].score` **恒非 nullish**：`topList` 是
  `round4(e.score)` 而 `rankIds` 的三种聚合都是算术表达式 ⇒ 最差是 `NaN`，且 JS 数字串不含
  `"` / `,` / 换行 ⇒ `csvCell` 的加引号支不可达。⚠ **同一手法在 B10 上是 RED**——
  `evidenceText` 的 `ownScore` / `otherScore` **真的可以是 `null`** ⇒ 判据靠「入参能不能取到
  nullish」，不是「看起来一样」）、**1 条测试缺口**（M03 把 `widen` 的 `List.copyOf` 换成
  `new ArrayList<>`：Java-only 断言 1 只钉了**源表**不可变、没钉抬进 `DETAIL_COLUMNS` 的那
  **11 份副本** ⇒ 补一段 `forEach` 断言后转红，**#256**）⇒ 累计反向验证 **476 → 565 处**
  （**548 RED + 17 ⓒ**，「跑绿先怀疑夹具」累计 **99 → 103**）。
  ⚠ 语料纪律：K7 的十五例一律喂 `runChecks` 的**真实产物** `details.*`（**不手拼行对象**，
  否则 getter 的入参形状与生产路径分叉），反向验证逼出**新语料 C6**（三列配置 `RC_CONFIG2`）
  **一份补三处夹具缺口**——`conflictText` 的**长度 ≥2** 支、`sharedTexts` 的**非空**支
  （`SHARED_TEXT_MIN_IDS=3` 要三个 ID 共用）、`placeholderTexts` 的**命中**支；
  **综合语料 C1 一行未动**（它被 G 段 17 条用例共用，改一个向量会让十几例一起漂）。
  ⚠ 另记两条**反向验证 harness 事故**（**#257**）：跨 turn 的后台扫描进程被杀 ⇒ 变异体
  `BOM = ""` **残留在源文件里**（靠核对 md5 `2503d73a…` 发现、从备份还原）；E07 让测试类的
  `countOf(haystack, "")` 步长为 0 ⇒ **测试 JVM 死循环、`mvn` 永不返回**（修法是 `countOf`
  加空串闸 + harness `run()` 加 `timeout=600`）。
  ⚠ 端点数仍是 **0**（要到 V7 才有）；**零新增第三方依赖 · 主类零新增 · 纯 core · 宿主无需
  注册任何 SPI 或 Bean**（`@Bean` 总数仍 **19**、Bean 覆盖点仍 **17** 个、无条件 501 仍 **0**、
  `/api/vector-qa/**` 仍 **404**）。`mvn -B test` **BUILD SUCCESS**：core **129** 类 / **1347** 例
  + server 42 类 / 364 例 = **171 类 / 1711 例**（净增 **1 个测试类 / 21 例**，全在 core，
  **主类 128 → 128**）；语料漂移门禁 `bash parity/verify-goldens.sh` →
  **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**。

- **V4 已交付（库外评测 = `evaluate.js` 整文件，第七次连续纯 core）**：
  `parseTestset`（`:21–:54`）/ `runEvaluate`（`:62–:130`）/ `rejectionSweep`（`:133–:161`）/
  `DETAIL_COLUMNS`（`:163–:170`，**3 张表 / 35 列**）+ `COLS` / `ID_SEP` 两个模块私有常量，
  合计 **161 行代码**（整文件 **172 行** = 8 行文件头注释 + 空行）⇒ Java 侧新增 **1 个主类**
  `core/vectorqa/VectorQaEvaluate`（**1013 行**、膨胀比 **≈6.3×**）：三个函数 + 十个 record
  （`TestRow` / `Testset` / `TestsetStats` / `EvalRow` / `RejectRow` / `Rejection` /
  `EvalSummary` / `EvalDetails` / `EvalResult` / `Opts`）+ `Rejectable` 一个接口
  （`rejectionSweep` 的入参只读 `top1Score` 与 `status` 两个键 ⇒ 测试可以喂自己的行类型）。
  ⚠ **`evaluate.js` 到此整文件清零**（`module.exports` 那 1 行 4 个导出名已作为
  `evaluateExportsSource` 机械抽取进 golden）⇒ `tools/vector-qa/` 七个文件里
  `store.js` / `texts.js` / `workbook.js` / `checks.js` / `evaluate.js` 五个已清零，
  只剩 `embed.js`（134 行，**V5**）与 `worker.js`（105 行，**V6**）。
  **J 段 53 例** golden 0 diff（表面与常量 5 / `parseTestset` 18 / `runEvaluate` 17 /
  `rejectionSweep` 9 / CSV 导出与列定义 4，含 **2 条 throws**：维度不符 / 查询向量缺失；
  生成器 5118 → **5989 行**、**二十个顶层段**，core golden **739 → 792 例 / 1217853 字节**，
  md5 `ec05d1daf841560548a3f14ce78b83ad`；子对象比对实证**既有 739 例逐字未变**——
  既有顶层键里**只有 `caseCounts` 变了**，新增顶层键 = **7 个 `*Source`** + `evaluate`，
  **19 个既有段的用例对象一个没动**；机械抽取串 core **74 → 81** 条 / 全工程 **90 → 97** 条、
  **server 那份 40 例 `cmp` 逐字节相同**）
  + 夹具 `VectorQaGolden` 2566 → **2757 行** + 1 个测试类 `VectorQaEvaluateTest`
  （**1201 行 / 27 个方法** = 15 个按 golden 分组 + **12 个 Java-only 断言**，
  Java-only 累计 **94 → 106**）。
  ⚠ **`oosById` 不抄第二份**：Node 是 `C.BY_ID_COLUMNS.concat([['topkHits', '前k名命中']])`
  ⇒ Java 侧 `oosByIdColumns()` 直接 `addAll(VectorQaCsvExport.BY_ID_COLUMNS)`，**前 10 列是
  同一批 `Column` 实例**（`isSameAs` 断言钉住，连 `widen` 抬进 `DETAIL_COLUMNS` 的那份副本
  一起钉），且**不需要** V3b-5 的 `lift`（行类型同为 `IdAccuracy`，这正是它与
  `checks.DETAIL_COLUMNS.looById` 的区别）。⚠ 台账 **#256** 那条预言在这一批**兑现**：
  「`pct` 仍必须照抄，因为 `evaluate.js:167` 的 `oosById` 也 `concat` 它」⇒
  `BY_ID_COLUMNS.accuracy` 去掉 `pct` 现在会让 **J 段的 display 投影**变红（**N01 由 ⓒ 转 RED**）。
  ⚠ **一处刻意的可见性放宽**：`toCsv` **不在** `VectorQaEvaluate` 里（Node 侧 `evaluate.js`
  也没有自己的 `toCsv`，走 `C.toCsv`）⇒ `detailCsv` 委托 `VectorQaCsvExport.toCsv`，
  而 `oos.topk` 那一列的 getter 要调 `joinTopk` ⇒ 把 `VectorQaCsvExport.joinTopk` 从
  `private` 放宽成**包内可见**（`lift` / `joinConfused` / `joinEvidence` 仍 private，
  测试类两侧都钉；⚠ 于是 V3b-5 那条「四个文案函数都是 private」的 Java-only 断言
  改成「`joinTopk` 自 V4 起是例外」）。
  ⚠ 另有**五条口径**只有逐字全比才抓得住（详见 `docs/03-parity-testing.md` §3.36）：
  ① `top1Score` 是**第一名 ID 的最高余弦**（`.max`）而**不是**聚合分——缺省与 `topkMean`
  聚合下两者全等、**`vote` 聚合下分道扬镳**（且不保证谁大）；② `f1` 的 `precision` 走**真值**
  判断（`precision ? round4(2pr/(p+r||1)) : 0` ⇒ `p = 0` 与 `p = null` **都**给 0）；
  ③ `expectedIds` 的 `split(ID_SEP)` 要 **`-1`** 语义（省略 limit 会吃掉尾随空串，虽然随后被
  `filter(Boolean)` 丢掉，但**去重**用的是 `Set` 的插入序）；④ 负样本的 `EvalRow` 是 **17 个键**、
  正样本 **21 个键**，差集恰是 `excludedExpected` / `negativeTop1` / `positiveTop1` / `rejection`
  四个，且 `excludedExpected` **紧跟** `rank`；⑤ `rejectionSweep` 的 `bestF1` 用
  `reduce((a, b) => b.f1 > a.f1 ? b : a)` ⇒ **并列取第一个**（严格大于）。
  ⚠ `Testset` 有**两种形状**：缺 `query` 列时早退成 `{ok:false, errors, warnings:[], rows:[]}`
  **四个键**（`sheet` / `stats` 是 `undefined` ⇒ Java 侧 `null`），正常支是**六个键**。
  ⚠ **反向验证（V4，详见 `docs/03-parity-testing.md` §3.36）**：三个源文件共 **115 处**变异体
  ⇒ **109 RED + 6 条可证明等价（ⓒ）**。第一轮是 **99 RED + 16 GREEN**：16 条里 **10 条是真
  语料缺口**（`J05` / `J07` / `J11` / `J12` / `J14` / `J17` / `K15` / `E03` / `F04` / `B01`）
  ⇒ **补 9 例 golden**（J1 五例 + J2 三例 + J3 一例；**只加不改**——既有 44 例与综合语料
  C1 / EV1 / EV2 **一字未动**）后**全部转红**；另 **6 条给出等价证明**（`A04` 的 `|| ''`
  不可达、`A05` 的余弦**恒非 `-0` 且恒非 NaN** ⇒ 裸减法与 `Double.compare` 同号恒等、
  `G03` 的 `precision === 0` 两支都得 0、`G04` 的 `|| 1` 兜底不可达、`I01` 的尾随空串随后被
  `filter(Boolean)` 丢掉、`J04` 的 `"undefined"` 与 `"null"` 都非空）⇒ 累计 **565 → 680 处**
  = **657 RED + 23 ⓒ**，「跑绿先怀疑夹具」累计 **103 → 119**。
  ⚠ 逼出**两条夹具缺陷**（**#259**）：① 生成器把 `runEvaluateWideLibraryVote` 的投影写成
  `result.summary.judged`——`runEvaluate` 用 `...judged` **展开**，产物上压根没有 `judged`
  这个键 ⇒ `assertNoUndefined` 把整例**改判成一条 `throws`**（golden「合法却什么都没观测到」；
  与 #245 同源而方向相反：那次是 `JSON.stringify` 静默丢键，这次是断言把用例换了性质）；
  ② `B01`（`libraryIdx` 去掉 `break`）在 **C1 上不可观测**——`extractTexts` 的 `byText` 是
  **按行（按 ID）**建的 ⇒ C1 的「人工客服」是 H 的 `问题` 与 I 的 `答案` **两个各自单列**的
  item，`fields` 都只有一个元素 ⇒ 得靠新语料 **MF1**（同一个 ID 的两列写**同一条**文本）才转红，
  且**只有 `topkMean` 观测得到**（`max` 与位置无关；`vote` 下 A 两例都拿满 `aggregateK` 票）。
  ⚠ 端点数仍是 **0**（要到 V7 才有）；**零新增第三方依赖 · 纯 core · 宿主无需注册任何
  SPI 或 Bean**（`@Bean` 总数仍 **19**、Bean 覆盖点仍 **17** 个、无条件 501 仍 **0**、
  `/api/vector-qa/**` 仍 **404**）。`mvn -B test` **BUILD SUCCESS**：core **130** 类 / **1374** 例
  + server 42 类 / 364 例 = **172 类 / 1738 例**（净增 **1 个主类 + 1 个测试类 / 27 例**，
  全在 core，**主类 128 → 129**）；语料漂移门禁 `bash parity/verify-goldens.sh` →
  **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**。

- **V5 已交付（分段向量化 = `embed.js` 整文件，第八次连续纯 core，而且是「一口气加 4 个类」的一批）**：
  `tools/vector-qa/embed.js` 的 `SEGMENT_SIZE` / `class VectorQaError extends Error` /
  `segmentHash`（**模块私有**）/ `segFile`（**模块私有**）/ `embedAll` / `embedQueries`
  （`module.exports` 那 1 行 **5 个**导出名），合计 **103 行代码**
  （整文件 **134 行** = 103 代码 + 21 注释 + 10 空行）⇒ Java 侧新增 **4 个主类 / 766 行**：
  `core/vectorqa/VectorQaEmbed`（**517 行**）+ **三个原计划里没有的类**
  `VectorQaException`（**135 行**）/ `VectorQaEmbeddingPort`（**62 行**）/
  `VectorQaEmbeddingAdapter`（**52 行**），按整文件算膨胀比 **≈5.7×**、按代码行算 **≈7.4×**。
  ⚠ **`embed.js` 到此整文件清零**（`module.exports` 那 1 行已作为 `embedExportsSource`
  机械抽取进 golden）⇒ `tools/vector-qa/` 七个文件里 `store.js` / `texts.js` / `workbook.js` /
  `checks.js` / `evaluate.js` / `embed.js` **六个已清零**，只剩 `worker.js`（105 行，**V6**）。
  ⚠ **为什么多出三个类**：`VectorQaException` 原先被算在 `VectorQaEmbed` 里，实测它的
  `code` / `statusCode` / `jsString()` 三件套是 **V6 的 worker 终态**与 **V7 的错误外壳**
  都要复用的东西 ⇒ 单独成类；`VectorQaEmbeddingPort` / `VectorQaEmbeddingAdapter` 则是
  **语料逼出来的**——原计划「只写适配层，不动内核」，但 E 段那 **34 例**错误 / 取消 / 抽检路径
  要在 golden 里逐字复现「第 N 次调用抛错 / 第 M 次调用后取消 / `stats` 的键序」，
  **只有假实现能做到**（生产实现会真打模型）⇒ 必须先把 `EmbeddingService` 抽成**三方法**只读接口
  `VectorQaEmbeddingPort`（`embeddingStatus()` / `embedTexts(texts, cache, stats)` /
  `verifyEmbeddingConsistency(text, vector)`，与 `embed.js` 那三个调用**一一对应**）。
  ⚠ **取消与开关都不是端口方法**：取消是 `VectorQaEmbed.Request` 上的
  `BooleanSupplier shouldCancel`（`null` 等价于 JS 的「传了个非函数」⇒ 永不取消），
  `enabled` 从 `embeddingStatus()` 的返回体里读 ⇒ **端口面恒等于 `embed.js` 的真实调用面**。
  ⚠ `VectorQaEmbeddingAdapter` **尚未装配**（V5 **零新 Bean / 零新 SPI 注册**，
  注册成 Bean 是 V7b 的事）。
  **E 段 79 例** golden 0 diff（E0 导出面与常量 5 / E2 `embedAll` 正常路径 8 /
  E3 断点续跑 **18** / E4 错误与取消 17 / E5 缓存一致性抽检 **14** / E6 `embedQueries` 17；
  生成器 5989 → **7088 行**、**二十一个顶层段**，core golden **792 → 871 例 / 1426195 字节**，
  md5 `3c4afdadaf853f9e38829234affd3d38`；子对象比对实证**既有 792 例逐字未变**——
  既有顶层键里**只有 `caseCounts` 变了**，新增顶层键 = **28 个 `embed*Source`** + `embed`；
  机械抽取串 core **81 → 109** 条 / 全工程 **97 → 125** 条、
  **server 那份 40 例 `cmp` 逐字节相同**、**双跑 `cmp` 逐字节相同**）
  + 夹具 `VectorQaGolden` 2757 → **2938 行** + 1 个测试类 `VectorQaEmbedTest`
  （**926 行 / 6 个 `@Test` + 1 个 `@AfterAll` 覆盖守卫** = 6 个按 golden 分组
  + **2 条 Java-only 断言**，Java-only 累计 **106 → 108**）。
  ⚠ **6 个分组方法是十一批里最少的**，因为 E 段六个分组各由**一个** `@Test` 按显式清单跑完；
  那道 `@AfterAll sectionIsPartitionedAndCovered` 做的是**五分组 + E0 恰好铺满 79 例
  且与 golden 键集双向一致**的守卫（照 V3a 那次「`maths` 段被两个类共享 ⇒ 静默漏测」的教训）。
  ⚠ **E3 那 18 例钉的是断点续跑的五项连乘判据**（`saved` 存在 + `hash` 相同 + `model` 相同 +
  `vectors` 是数组 + 长度相同）⇒ **1 命中 + 13 种单独不命中** + 段基址 + 统计聚合
  + 老文件兼容 + 连跑两趟。⚠ **测试类一条期望值都不写死**：只读 golden 的 `args`
  重建现场（假服务脚本 `{threw,value}` / `{threw,error}`、逐字节断点种子 `seed[{name,raw}]`、
  取消计数器 `cancelAt` / `cancelTruthy`），两侧过**同一个序列化器** ⇒ 对称归一。
  ⚠ **`segmentHash` 的两个空值口径拍不进语料**（Node 侧真传 `null` 进 `model` / `texts`，
  产物会带 `undefined` ⇒ 直接撞生成器纪律 **13** 的 `assertNoUndefined`）⇒ 改由 **2 条
  Java-only 断言**钉住：`model` 为 null 时 JS 的字符串拼接折成字面量 `"null"`
  （**不是** `"undefined"`）、`texts` 里的 null 按 `Array.prototype.join` 折成**空串**。
  ⚠ **反向验证（V5，详见 `docs/03-parity-testing.md` §3.37）**：两个源文件共 **118 处**变异体
  ⇒ **106 RED + 6 条可证明等价（ⓒ）+ 3 条不可达的防御分支（ⓓ）+ 3 处「变异面已消除」**。
  第一轮 **114 处 → 97 RED + 17 GREEN**；那 17 条 GREEN **拆成四堆**——
  ① **6 条语料缺口** ⇒ 补 **6 例** golden（E3 **+5** / E5 **+1**；**只加不改**，
  既有 73 例与 `HASH_INPUTS` / 断点种子语料**一字未动**）后第二轮逐条复跑**全部转红**；
  ② **6 条 ⓒ**（`C07` / `C09` / `E05` / `J03` / `J05` / `J07`，判据见 §3.37）；
  ③ **3 条 ⓓ**（`F12` / `J04` / `J02b`——判据是**同一个**：
  `tools/embedding-service.js:290–307` 的 `verifyEmbeddingConsistency` **四个出口恒含
  `similarity` / `rounded`**，`hitIndexes` 由 `EmbeddingService` 保证落在段内，
  且真跑出这些分支产物会带 `undefined` ⇒ **结构上不可能入语料**）；
  ④ **3 处「变异面已消除」**（本仓**新立的一类处置**：跑绿的原因不是等价、也不是不可达，
  而是**那段代码在扫描之前就已经被改掉了**）⇒ 累计 **680 → 798 处**
  = **763 RED + 29 ⓒ + 3 ⓓ + 3 消除**，「跑绿先怀疑夹具」累计 **119 → 125**。
  ⚠ 反向验证逼出**四处收口**（都已落地，别再回退）：① `VectorQaException.jsString()` 的
  **空 message 不带冒号**（`Error.prototype.toString()` 口径，golden 的 `embedErrorShape`
  第 5 项钉住）；② **删掉 `PARTIAL_DIR_NAME`**（与 `VectorQaStore.partialDir` 重复的死常量、
  全仓零引用）；③ `segmentHash` 的**空值口径改成与 JS 逐字一致**（见上面那两条 Java-only）；
  ④ **删掉 `numberOf`**，`embedQueries` 的 `configuredDim` 直接用
  `JsonValues.jsNumber(status.get("dim"))`（缺键给 **NaN**，与 JS 模板插值同形；
  原先兜 `0` 反而分叉 ⇒ **变异体的行为被采纳为正确实现**）。
  ⚠ 另记**两条 harness 事故**（**#262**）：① **跨 turn 的孤儿扫描进程**——V3b-5 那轮的
  `python3 /tmp/v3b5/mut/mutv3b5.py` 在交付后**一直活着**（沙箱内 `ps` 看不见，PID namespace 隔离），
  用户手工 kill 掉它阻塞中的 surefire 子进程后它从阻塞里返回、跑完剩下 **89** 处
  （全 `INVALID`、`RED 0 / 89`、`EXIT=0`），期间**每 25 s 把 `VectorQaCsvExport.java`
  还原成它自己那份旧备份**（668 行、`joinTopk` 还是 `private`）⇒ core 编译不过
  （`VectorQaEvaluate.java:946` 调它，V4 已放宽成包内可见）。靠核对 **5 个源文件 md5**
  发现、从备份还原成**正确的 673 行版** ⇒ **新立纪律**：每批收尾前**必须核对被扫源文件 md5**，
  且**长任务绝不 `nohup &`**（本轮 nohup 起的扫描随父 shell 僵死、日志 0 字节、
  源文件停在被变异状态），改用 `exec_command` + `write_stdin` 轮询**在同一 turn 内跑完**；
  ② `mutv4.py` 末尾那个 `RED x / y` 计数器**判据写反**（`endswith("RED")` 恒假）⇒
  `mutv5.py` 改成 `startswith("RED")`，两轮日志的 `RED 97 / 114`、`RED 9 / 18`
  都是**修好之后**的数。
  ⚠ **红线不新增也不关闭**（§6 那 20 条里没有一条讲 `embed.js`；第 **12** 条剩下的
  **生成条件三值逻辑**仍在 `worker.js:59` ⇒ 属 **V6**）；端点数仍是 **0**（要到 V7 才有）；
  **零新增第三方依赖 · 纯 core · 宿主无需注册任何 SPI 或 Bean**（`@Bean` 总数仍 **19**、
  Bean 覆盖点仍 **17** 个、无条件 501 仍 **0**、`/api/vector-qa/**` 仍 **404**）。
  `mvn -B -o test` **BUILD SUCCESS**：core **131** 类 / **1380** 例
  + server 42 类 / **358** 例 = **173 类 / 1738 例**（净增 **4 个主类 + 1 个测试类 / 6 例**，
  全在 core，**主类 129 → 133**；⚠ 总数与 V4 相同是**巧合**：core +6 例、
  server 那 6 例 `NodeParityTest` 因工作区外 `data/` 消失而**整类自跳过** ⇒ 一增一减相抵）；
  语料漂移门禁 `bash parity/verify-goldens.sh` → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**。

- **V6 已交付（计算子进程 = `worker.js` 整文件，⚠ 第一次两个模块同时增类，也是 `tools/vector-qa/` 的收官批）**：
  `tools/vector-qa/worker.js` 的 `main(dir, runId)`（`:26–:77`）+ `send`（`:22–:24`）+
  `if (require.main === module)` 那半（`:79–:103`）+ `module.exports`（`:105`），
  合计 **85 行代码**（整文件 **105 行** = 85 代码 + 13 注释 + 7 空行）
  ⇒ Java 侧新增 **5 个主类 / 1169 行**：core 的 `VectorQaWorker`（**321 行**，业务全过程）
  + `VectorQaWorkerMain`（**273 行**，CLI 那一半：`argv` 解析 / 三个退出码 / `failed` 终态兜底 /
  父死子亡看门狗），server 的 `spi/VectorQaWorkerLauncher`（**95 行**）
  + `adapter/ForkedJvmVectorQaWorker`（**371 行**，默认实现）
  + `adapter/InProcessVectorQaWorker`（**109 行**，对拍夹具与退路），
  按整文件算膨胀比 **≈11.1×**（本工程分母有意义的批次里最高）。
  ⚠ **原计划只有一个类，实测必须拆成「业务」与「CLI」两个**：否则 M 段那 52 例语料
  没法绕开 `argv` 与 `System.exit` 直调 `main`。
  ⚠ **`worker.js` 到此整文件清零** ⇒ **`tools/vector-qa/` 七个 Node 文件全部移植完毕**
  （`store.js` / `texts.js` / `workbook.js` / `checks.js` / `evaluate.js` / `embed.js` / `worker.js`），
  ✅ **V7 已交付 ⇒ `routes/vector-qa.js`（998 行 / 19 个端点）整文件清零，
  Phase 4 的 Node 侧一行不剩**（V7a + V7b 合并成了一轮）。
  ⚠ **膨胀比高的原因不是逻辑复杂**（85 行代码），而是 Node 侧那 105 行里
  **一行进程管理代码都没有**——`spawn` 那半在 `routes/vector-qa.js` 里；
  而 Java 侧的 SPI + 两个实现**必须在 V6 就建好**（M 段语料要靠 `InProcessVectorQaWorker`
  才拍得出来）⇒ 那部分工作量**从 V7b 提前到了 V6**。
  ⚠ **要命口径一：原计划那句「子进程不进 golden」被推翻了一半**。Node 的四个「进程级钉子」
  在 Java 侧落成 `VectorQaWorker.Options` 的**四个接缝**——`process.pid` → `pid()`、
  `process.send` + `process.connected` → `channel()`、被 monkeypatch 的 `writeJsonAtomic` →
  `onRunWrite()`、被 `FixedDate.now` 钉死的 `Date.now()` → `millis()`
  （⚠ **与 store 的时钟刻意分开**：前者只管进度节流，后者管落盘的 `startedAt` / `finishedAt`，
  合并会让「节流窗口」与「时间戳」互相污染、M6 那 7 例立刻失真）
  ⇒ 「**进程内一次完整运行**」因此可被语料复现；**进不了 golden 的只有进程边界本身**
  （`argv` / 退出码 / 两条 IPC 消息 / `console.error` / `disconnect`），那一半两侧各自用本语言的测试钉。
  ⚠ **要命口径二：反向验证逼出一处真修**。父死子亡的看门狗原先**每轮重新问**
  `ProcessHandle.current().parent()`，而**父进程一死本进程立刻被 reparent 到 PID 1**
  ⇒ 问到的恒是 init（永远活着）、看门狗**永不触发**、孤儿照跑；改成**启动时一次性**抓
  `ParentRef(pid, startedAt)` 再轮询比对（`startInstant` 兼防 **PID 复用**）。
  退出用的是 `Runtime.halt(2)` 而**不是** `System.exit(2)`——后者会跑 shutdown hook、可能被卡住，
  而「父死子亡」的全部意义就是**不留孤儿**。
  ⚠ **要命口径三：fat jar 的判据要往 jar 里看一眼**。只看「`java.class.path` 是单个条目 + `.jar` 后缀」
  会被 surefire 的 `surefirebooter*.jar` 骗过（它会拼出一条 `ClassNotFoundException` 的命令）⇒
  实测判据是**三条同时成立**（单条目 + `.jar` + jar 里真有
  `org/springframework/boot/loader/launch/PropertiesLauncher.class`）。
  好消息是 **`PropertiesLauncher.class` 随默认的 `JarLauncher` 布局一起打进 jar** ⇒
  **V6 不需要改 pom**（不必切 `<layout>ZIP</layout>`）、**不需要新 Maven 构件**。
  ⚠ **要命口径四：三处刻意不做**。① 父进程侧的 `addShutdownHook → SIGTERM → 5 s → SIGKILL`
  **归 V7b** 的 `VectorQaJobRegistry`（hook 要知道「哪些运行还活着」，装在 launcher 里就得挂一张静态活表；
  ⚠ **实测 V7 没做** ⇒ 最终由 **V8b** 落地，且落点挪到 `VectorQaMaintenance`，见下面的 V8b 交付块）；
  ② 配置口 `graph-builder.vector-qa.worker.jvm-args` **延到 V7**（`GraphBuilderProperties`
  目前没有 vector-qa 段 ⇒ `jvmArgs` 走构造器缺省，值与原方案逐字相同）；
  ③ `mvn spring-boot:run` 形态的真 fork 冒烟**没跑**（沙箱禁绑端口），复现命令已写进
  `docs/04-integration-guide.md` **§8.1 ⑤**。
  ⚠ **V6 零新增错误码**：worker 抛的是**普通 `Error`** 而**不是** `VectorQaError`
  （Java 对位 `IllegalStateException`），三句文案**逐字照抄**，连 CLI 那句
  `用法：node tools/vector-qa/worker.js <任务目录> <运行ID>` 都照抄——它是给人看的**复现命令**，
  「就地更正」成 `java VectorQaWorkerMain` 反而是**改坏运维手册**（反向验证的 `M01` 因此必须红）。
  契约面新增的是 `docs/02-api-contract.md` **§7.7**（四句文案 / 三个退出码 + SIGTERM 的 **143** /
  stdout 三种消息 / 运行记录的中途 **12 键**与终态 **13 键**键序）。
  ⚠ **红线 #12 关闭**：`worker.js:59` 那一行
  `matrixFile: fs.existsSync(matrixFile) || excluded.size ? null : matrixFile`
  就是 20 条红线里**最后一处**未落地的三值逻辑，M5 那 **3 例**专钉
  （首次 + 未排除 ⇒ 生成 / 重跑 ⇒ 不生成 / 有排除 ⇒ 不生成）
  ⇒ ⚠ **§6 的 20 条红线到此全部关闭**；**V6 不新增红线**。
  ⚠ **真 fork 冒烟四种形态已实测**：fat jar + `PropertiesLauncher` + `env -i` 清空环境 ⇒ 退出码 **0**、
  exploded classes 朴素 `-cp` ⇒ **0**、SIGTERM ⇒ **143**（且盘上**停在 `running`**，
  终态没机会写 ⇒ 父进程必须自己补 `cancelled`，归 V7b）、父死子亡 ⇒ **2**。
  ⚠ **`@Bean` 19 → 20、Bean 覆盖点 17 → 18**（新增 `vectorQaWorkerLauncher`，
  `@ConditionalOnMissingBean` 缺省给 `ForkedJvmVectorQaWorker`）；
  **端点数仍是 0**（要到 V7 才有）、无条件 501 仍 **0**、`/api/vector-qa/**` 仍 **404**。
  ⚠ **对拍语料**：golden **二十二段 / 923 例**（M 段 **52 例**：M1 缺件与非法运行记录 18（全 `throws`）/
  M2 库内质检 12 / M3 库外评测 6 / M4 `excludedIds` 6 / M5 `matrixFile` 三值 3 / M6 进度节流 7），
  core golden **871 → 923 例 / 1426195 → 1743187 字节**、
  md5 `3c4afdad…` → **`5f80e76f7b56b82921fd5d0ed1edbae2`**；
  **server 那份 40 例 / 28940 字节 `cmp` 逐字节相同**（md5 仍 `ae45e633a364d398a2b2147e53cbb594`）；
  生成器 `parity/dump-vectorqa.js` **7088 → 7641 行**（**+553**，是十一批里**最少**的一次——
  M 段没有新机制要发明，四个钉子全是「把已有的全局换成可注入的参数」）；
  夹具 `VectorQaGolden` **2938 → 3095 行**；机械抽取串 core **109 → 141** 条
  （M 段 **32** 条 / 105 行，是二十二段里**密度最高**的一段）、全工程 **125 → 157** 条。
  ⚠ **「既有语料一字未动」已实证**：把新旧 golden 的**既有 137 个顶层键**逐个按
  `JSON.stringify`（键排序后）比 ⇒ **既有 871 例逐字未变**，既有顶层键里**只有 `caseCounts` 变了**
  （`total` 871 → 923、新增 `worker: 52`），新增顶层键 = **32 个 `worker*Source`** + `worker` 段本身，
  **删除的顶层键 0 个**。
  ⚠ **反向验证 130 处 → 124 RED + 5 条可证明等价/不可达 + 1 条变异体自身编译不过**
  （扫描面 = V6 落地的 **7 个源文件**，分七组：W 46 / M 28 / V 3 / T 7 / R 9 / F 31 / I 6）。
  **第一轮只有 106 RED + 23 GREEN + 1 INVALID**，那 23 条 GREEN 按纪律「先怀疑夹具」逐条定性 ⇒
  **18 条补断言后转红**（定向复跑逐条验过 **`RED 18 / 18`**）、**5 条给出判据后登记保留**
  （`W11` 键序等价 / `W36` 变异面被夹具吸收 / `I05` 空操作 / `F08` 既有 `catch` 已折成 `false`
  四条 ⓒ + `F31` cancel 直接 SIGKILL 一条 ⓓ）。
  ⚠ **18 条里 11 条是同一个新根因：「拿被测常量当期望值」的自引断言**——
  测试写 `isEqualTo(SomeClass.CONSTANT)`，常量被改错时**断言与 fixture 一起跟着错**、测试照样绿。
  此前各批也大量这么写，但那些常量本身被**机械抽取串**钉着（改了就与 Node 源码串不符 ⇒ 会红）；
  V6 这六个常量（`ERROR_USAGE` / `EXIT_FAILED` / `PROPERTIES_LAUNCHER_ENTRY` /
  `PROPERTIES_LAUNCHER_CLASS` / `LOADER_MAIN_PROPERTY` / `STATUS_FAILED`）**没有对应的抽取串**
  （Node 侧压根没有 `PropertiesLauncher`）⇒ 自引断言在这里**第一次失去了外部锚**
  ⇒ **新立一条测试侧纪律**（「**字面量纪律**」，⚠ 不占「生成器纪律 1–14」那个编号序列）：
  **凡是「Java 侧独有、无机械抽取串可对」的常量，测试的期望值一律写字面量、不许引被测常量**。
  另 5 条是「V6 新加的方法没被任何测试引用」（`W07`–`W09`、`V02`、`V03`）、
  3 条是「逻辑在 `private static` 或 `ProcessBuilder` 的副作用里，测试够不着」
  （`F21`、`F24`、`F25` ⇒ 一律**抽包内 seam** 而**不是**放宽到 `public`：
  `parentRefOf` / `applyChildEnvironment` / `handleStdoutLine` / `tryParse`）、
  1 条是「夹具用 `"y".repeat(100)` 填充 ⇒ 首尾同字，头截与尾截结果一样」（`F27` ⇒
  换成可区分的 `"ABCDEFGHIJ" + "y".repeat(90)`）。
  ⚠ **累计 798 → 928 处**（**887 RED + 33 ⓒ + 4 ⓓ + 3 处变异面已消除 + 1 处变异体自身编译不过**），
  「跑绿先怀疑夹具」累计 **125 → 143**；台账 **#263–#266**，见 `docs/03-parity-testing.md` **§3.38**。
  ⚠ **harness 事故第三次撞同一根因**（#257 ① / #262 ① / 本轮）：`exec_command` 的 session 被回收时
  `python3 mutv6.py` 变成**宿主机上的孤儿进程**、继续每 25 s 把源文件还原成旧备份，
  而沙箱内 `ps` / `pgrep` **看不到它** ⇒ 只能靠宿主机手工 `kill`。
  **纪律：反向验证扫描必须在同一个 turn 内跑完**（`exec_command` + `write_stdin` 轮询），**绝不 `nohup &`**。
  ⚠ **零新增第三方依赖**（`ForkedJvmVectorQaWorker` 只用 JDK 的 `ProcessBuilder` / `ProcessHandle` /
  `ZipFile`）；⚠ **交付前已核对 7 个被扫源文件的 md5 与备份逐一相同**。
  `mvn -B -o test` **BUILD SUCCESS**：core **132** 类 / **1390** 例
  + server **43** 类 / **366** 例 = **175 类 / 1756 例**（净增 **5 个主类 + 2 个测试类 / 18 例**，
  ⚠ **第一次两个模块同时增类**：core +10 例、server +8 例；**主类 195 → 200**；
  `NodeParityTest` 仍贡献 **0** 例）；
  语料漂移门禁 `bash parity/verify-goldens.sh` → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**。

- **V7 已交付（`routes/vector-qa.js` 998 行**整文件清零** ⇒ Phase 4 的 Node 侧**一行不剩**；V7a + V7b 合并成一轮）**：
  **19 个端点全部实现**（端点数 **0 → 19**、全工程 **52 → 71**）、`@Bean` **20 → 26**、
  Bean 覆盖点 **18 → 24**（六个新覆盖点见 `docs/04-integration-guide.md` §4）。
  ⇒ Java 侧新增 **12 个主类 / 3757 行**：server 的 **11 个 3580 行**——
  `service/VectorQaService`（**1380**，19 个端点的业务半）/ `service/VectorQaJobRegistry`（**1135**，
  两条全局串行队列 + 位置号 + 取消 + 删除 + 重启恢复 + `prune`）/ `web/VectorQaRouter`（**393**，
  19 条映射规则 + `matchRoute` + WHATWG 口径的最小 URL 解析 + `removeDotSegments` + `RAW` 哨兵）/
  `web/VectorQaQuery`（**120**，`URLSearchParams` 口径的查询串解析）/ `web/VectorQaController`（**104**，
  Servlet 皮：`read` / `write` / `dispatch` 三面）/ `service/VectorQaRouteException`（**89**）/
  `web/VectorQaHttpResponse`（**88**，捕获式实现，头的插入序用 `LinkedHashMap` 保住）/
  `web/VectorQaRouteContext`（**87**，`parseBody` 的 20MB 上限与严格 JSON）/
  `service/VectorQaMaintenance`（**86**，`initMethod="start"` 一次 reconcile+prune、之后每小时一次）/
  `service/VectorQaLogSink`（**60**，存在的理由是 golden 要**逐字比日志行**）/
  `web/VectorQaHttpRequest`（**38**，存在的唯一理由是「**不启 Servlet 容器**也能回放 182 例」）
  ——再加 core 的 **1 个** `core/vectorqa/VectorQaDetailRows`（**177**，14 张明细表的
  「JSON 行 ↔ 具名 record」往返 + `display` 投影，⚠ Node 侧**没有对位物**）。
  V6 的三个类顺带各扩一点：`VectorQaWorkerLauncher` SPI 95 → **148**、`ForkedJvmVectorQaWorker`
  371 → **416**、`InProcessVectorQaWorker` 109 → **131**（⚠ V8 修竞态后 **139**）。
  **998 → 3757 行 ≈ 3.8×**（按 **855** 行纯代码算 **≈4.4×**）——⚠ 是 Phase 4 各批里**最低**的倍率：
  路由层没有数值口径要复刻，**倍率可以当「这一面有没有算法」的粗判据**。
  ⚠ **golden 加第三份产物**：`parity/dump-vectorqa.js` 7641 → **10374** 行（**+2733**）并加
  `--routes-out`（⚠ 这个参数**不能省**：省了就只写前两份、routes 那份会停在旧值上被门禁判漂移），
  新文件 `graph-builder-server/src/test/resources/parity/vectorqa-routes-golden.json`
  = **182 例 / 471825 字节**、md5 `b70b488032ccd063d1d799c7241624e6`；**L 段一个顶层段装完**
  （只读半**实测 93 例** + 写半 **89 例** = **182**，两半恰好铺满、不重不漏）；状态码分布
  **200×108 / 400×27 / 404×22 / 409×17 / 413×2 / 204×2 / 500×2 / `handled=false`×2**，
  `bodyKind` **json 173 / csv 5 / empty 2 / none 2**；机械抽取串 **157 → 250 条**
  （新增 `routeSources` 的 **93** 条）。✅ core golden **923 例逐字节未变**（md5 仍 `5f80e76f…`）、
  server workbook 那份仍 **40 例**（md5 仍 `ae45e633…`）。
  ⚠ 两个夹具**分住两处**：`VectorQaRoutesGolden`（**1745 行**）在
  `graph-builder-server/src/test/java/com/graphbuilder/server/parity/`（与其它 golden 夹具同目录），
  `VectorQaRouteSources`（**793 行**，93 条机械抽取串在 Java 侧的字面量副本）在
  `graph-builder-server/src/test/java/com/graphbuilder/server/service/`；L 段的**时序与沙箱归一**
  全在这两个夹具里 ⇒ **V8 第一次把测试夹具也列进反向验证的扫描面**。
  ⚠ **只有一个端点测试类**（取舍 ②）：`VectorQaRoutesEndpointTest`（V7 落地时 **95 行 / 186 例**
  = **4 道守卫** + 182 例脚本回放；V8 补两条断言后 **146 行 / 188 例**）——
  因为 embed 的**队列状态跨例继承**，拆成多个类会互相踩；另加 `VectorQaControllerTest` 钉
  Servlet 皮、`VectorQaDetailRowsTest` 钉 14 张表的 round-trip（含「库内
  `VectorQaCsvExport.detailCsv` 与库外 `VectorQaEvaluate.detailCsv` 必须**逐字节相同**」那条）。
  ⚠ **两处刻意没做**：① 原计划的 `VectorQaBodyLimitFilter` **不该做**——20MB 上限必须留在
  `VectorQaRouteContext.body()` 里，因为 Node 的 `parseBody` 是「**先累积再判长度**」
  （`bodyOver20MbIs413` 与 `bodyChunksAfterTooLargeAreIgnored` 两例钉的就是这个次序），
  挪进 Servlet `Filter` 会变成「**读之前就拒**」⇒ 与 golden 分叉；② 原计划的「两个 Runner」
  **没有独立成类**——`VectorQaEmbedRunner` / `VectorQaRunLauncher` 那两半分别落在
  `VectorQaJobRegistry` 的**两条队列**里（Node 侧本来就是同一个文件的模块级状态，
  拆成类反而要再造一层共享）。
  ⚠ **两处 `Content-Type` 刻意不同**：JSON 是 `application/json;charset=utf-8`（分号后**无**空格）、
  CSV 下载是 `text/csv; charset=utf-8`（**有**空格）——Node 侧就是这么写的，逐字节比出来的。
  ⚠ **V7 自己撞出两条真 bug**（golden 对拍**照不出来**，都是靠逐行读 Node 源码发现的）：
  ① `intentScopeOf` 原先把 `excludedIds` **也剥掉**，而 worker 的排除集正取自
  `run.intent.excludedIds` ⇒ 「排除非意图节点」**静默失效**；② `reconcileTask` 一度写
  `!status.equals("queued")`，而 `text()` 对**缺键返回 `null`** ⇒ NPE（Node 的 `!==` 对
  `undefined` 是安全的）⇒ **新立纪律：比「可能缺席的字段」一律走 `VectorQaJobRegistry.eq`**。
  V8 给这两条各留了一个反向变异体（`V8-S14` / `V8-J05`），都已 **RED**。
  ⚠ **配置口只落地 3 键**（`graph-builder.vector-qa.data-dir` / `…vector-qa.worker.jvm-args` /
  `…vector-qa.worker.kill-wait-millis`）：Node 侧其余环境变量都是**读一次就定**的常量，
  没有「运行期可调」的语义 ⇒ 不无脑开口子。
  ⚠ **本批留下的遗留**：父进程侧 `addShutdownHook → SIGTERM → 5s → SIGKILL` **仍未装**
  （`vectorQaMaintenance` 只有 `initMethod="start"` / `destroyMethod="stop"`，而 `stop()` 只关
  守护定时器、**不取消在跑的作业**）⇒ 宿主重启时子进程被 SIGTERM 打断、盘上停在
  `status:"running"`，要靠下次 `GET /tasks` 的 reconcile 才收敛。
  ✅ **这条遗留已由批次 V8b 关闭**（见下面「V8b 已交付」那一段）：hook 落在 `VectorQaMaintenance`、
  取消动作走 `VectorQaJobRegistry.cancelAllInFlight()`，`destroyMethod` 与 JVM hook 两条路都覆盖。
  `mvn -B -o test` **BUILD SUCCESS**：core **133** 类 / **1398** 例 + server **45** 类 / **563** 例
  = **178 类 / 1961 例**（净增 **12 个主类 + 3 个测试类 / 205 例**；**主类 200 → 212**）；
  语料漂移门禁 `bash parity/verify-goldens.sh` → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**。

- **V8 已交付（V7 那 **13 个源文件**的反向验证，⚠ **纯验证批 · 零语料改动**）**：
  **92 处 → 86 RED + 2 条可证明等价（ⓒ）+ 4 条无观测点（ⓓ）**，三轮收敛：
  第一轮**按面分派**（routes / web / launcher / wiring / detail 五面）得 **74 RED + 18 GREEN**；
  第二轮把那 18 条**全部改用不带 `-Dtest` 的全面复跑** ⇒ **2 条转红**（`V8-G05` / `V8-D10`）；
  第三轮补断言之后复跑 12 条 ⇒ **`RED 12 / 12`**（其中 `V8-D09` / `D10` / `D11` 在
  `-pl graph-builder-server -am` 下被 harness 打成 `COMPILE-RED`——reactor 停在 core ⇒
  改用 detail 面单跑才拿到干净的 `RED 3 / 3`）。
  ⚠ **本轮新立两条纪律**：
  ① **「测试面纪律」——`GREEN` 先怀疑测试面选窄了、再怀疑夹具**。`V8-G05` 与 `V8-D10`
  第一轮分别只跑 `ServerConfigurationWiringTest` 的 **5** 例与 `VectorQaDetailRowsTest` 的 **8** 例，
  换成全面复跑之后一个被 `inProcessFailureWritesTerminalRun` 抓住、一个被 L 段的 `routes`
  对拍抓住 ⇒ 与 V2b 那条「reactor 停在 core ⇒ server 报告不生成」是**同一类错误的第三面**
  （那一面是「假 INVALID」，这一面是「**假 GREEN**」）。⚠ 全面复跑约 **1.8 min/条**，
  只对**判不清的少数几条**用。
  ② **「跑红也要先怀疑夹具」——一条 RED 必须能说出「是哪个断言、为什么这个变异会让它红」**。
  `V8-G05` 那条 RED 的凶手**根本不是变异体**，而是一条 **V6 就带着的竞态 flaky 用例**：
  `InProcessVectorQaWorker` 的 `await()` / `exit()` 挂在 `finished` 闩上、`alive()` 却挂在
  `thread.isAlive()` 上（闩在 worker 主体的 `finally` 里落下、线程还要再过一会儿才真死）；
  同一份**未变异**源码单跑 **8** 次挂 **2** 次、且两次挂在**不同**的断言行上（`:255` / `:345`）
  ⇒ **根因修**成三个方法挂在**同一个栅栏**上（`alive()` = `finished.getCount() > 0`），
  改完 **14 / 14** 全绿。⚠ 与「跑绿先怀疑夹具」互为反面：那条说的是**绿了不一定对**，
  这条说的是**红了不一定对**。
  ⚠ **12 条转红的处置**：**2 条**靠改判测试面、**10 条**靠补 **7 条断言**
  （`1961 → 1968` 例，测试类仍 **178** 个）+ **抽 1 个包内 seam**
  （`VectorQaDetailRows.jsonValue` 从 `private static` 放宽到**包内可见**，纪律同 V6 的
  `tryParse` / `parentRefOf` / `handleStdoutLine`）。⚠ **14 张表的列定义里没有一个 getter
  交出裸 `Boolean`**——唯一的布尔字段 `OutlierRow.looWrong` 已被列的 getter 翻成
  「是 / 否」文案 ⇒ `D09` / `D10` / `D11` 三支靠语料**够不着或照不全**，只能钉对象层。
  ⚠ **最贵的一条判据是 `V8-G03`**：**走容器永远照不到** `DataPaths.vectorQaTasksDir()` 的
  `.normalize()`——实测 **Spring Boot 的 binder 在 `String → Path` 时自己就归一过了**
  （`/a/elsewhere/../nested` 绑进来是 `/a/nested`；已用 `Binder` + `MapConfigurationPropertySource`
  单独跑过一遍实证）⇒ 断言必须**绕开容器**直接 `new DataPaths(properties)`。
  同一个根因也让 **`V8-G04`** 成为 ⓒ（binder 对非 `String` 类型**把空串折成 `null`** ⇒
  `setDataDir` 的 `isEmpty()` 那一支在**容器路径上是死支**，而既有用例早就断过「空串折 null」
  却照样绿）。⚠ 两处都**照抄不删**：形态 B（`@Import` 并入平台）里宿主用 Java 代码直接调
  setter 时靠它们 ⇒ **「容器路径」与「直接调用路径」的可观测面不一样**，这是本轮提炼出的判据。
  ⚠ **2 条 ⓒ**：`V8-T01`（`start()` 不再 `reconcileAll`——它的**唯一观测点** `GET /tasks`
  自己就先 `prune()` 再逐任务 `reconcileTask(t)` **且会落盘** ⇒ 变异面被观测路径吸收）、
  `V8-G04`（同上）。
  ⚠ **4 条 ⓓ（无观测点）**：`V8-J03`（golden 的 **21 处 `activity`** 里 `runs` **恒为 `[]`**）、
  `V8-L09`（`terminate` / `destroy` / `cancel` **从没在线程活着时被调用过**）、
  `V8-H03` / `V8-H04`（改的是**夹具**的 `CHILD_EXIT_DELAY_MS`，跑绿**不等于等价**——
  去掉延时只是把竞态窗口关小、让判定变**不稳定**）。关掉这四条要么新增语料、要么给
  `InProcessVectorQaWorker` 加可阻塞接缝 ⇒ **都会让 golden 的 md5 变**，本批刻意不做。
  **四类相加恒等于 92**（`86 + 2 + 4`），⚠ 本批**没有「补语料」那一类**。
  ⚠ **扫描面第一次把测试夹具也列进去**（`VectorQaRoutesGolden`）：L 段的时序与沙箱归一
  全在夹具里，它写错了一样会让 182 例「**合法却错**」。
  ⚠ **累计 928 → 1020 处**（**973 RED + 35 ⓒ + 8 ⓓ + 3 处变异面已消除 + 1 处变异体自身编译不过**），
  「跑绿先怀疑夹具」累计 **143 → 155**（本轮 12 条：**2** 改判测试面 + **10** 补断言）；
  台账 **#267–#272**，见 `docs/03-parity-testing.md` **§3.39**。
  ⚠ **零语料改动** ⇒ **三份 golden 的 md5 逐字未变**，是 vector-qa 系列**第一个「一行 golden
  都没动」的批次**；**零新增第三方依赖 · 零改 `pom.xml` · 主代码只 +16 行注释**
  （`VectorQaDetailRows` 169 → **177**、`InProcessVectorQaWorker` 131 → **139**）。
  `mvn -B -o test` **BUILD SUCCESS**：core **133** 类 / **1399** 例 + server **45** 类 / **569** 例
  = **178 类 / 1968 例**（净增 **7 例 / 0 类**，全落在既有测试类里；**主类仍 212**）；
  语料漂移门禁 `bash parity/verify-goldens.sh` → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**。

**V8b 已交付（父进程关停面 = `docs/05` §5 D1「父死子亡」的另一半，2026-11-13）**

- **起因**（V7/V8 遗留清单里最硬的一条）：`vectorQaMaintenance` 只有 `initMethod="start"` /
  `destroyMethod="stop"`，而 `stop()` **只关守护定时器、不取消在跑的作业**，也没有 JVM shutdown hook
  ⇒ 宿主 `systemctl stop` / 重启时，fork 出来的计算子进程要么被顺手打断、要么变成孤儿，
  盘上停在 `status:"running"`，要等下次 `GET /tasks` 的 reconcile 才收敛
  （灰度期看起来像「挂了个任务不结束」）。
- **落点**（Node 侧**没有对位物**：Node 的 fork 子进程靠 `process.on('disconnect')` 自己退）：
  ① `VectorQaJobRegistry.cancelAllInFlight()`（**+67 行**，1135 → **1202**）——按 `taskId` 逐个
  **复用** `cancelTaskWork(taskId, false)`（排队的**立刻**写终态、活跃的发 SIGTERM），
  再等 `exited` **闩** `KILL_WAIT_MILLIS`，没退就 `destroy()` 再等一轮
  （与 `deleteTaskFully` **同一套序列**，只是**不删目录**），返回取消个数；
  ② `VectorQaMaintenance`（**+92 行**，86 → **178**）——`start()` 装 `vector-qa-shutdown` hook
  （显式 `setDaemon(false)`：daemon 位是**继承创建者**的，不钉就会跟着调用方漂）、
  `stop()` **先取消作业**再关定时器最后摘 hook（`removeShutdownHook` 的 `IllegalStateException`
  一律吞：JVM 正在退出时摘不掉也无所谓），并开一个 `shutdownHook()` 观测口
  （测试可以直接 `hook.run()` 把 hook 体在当前线程跑一遍，**不必真退一个 JVM**）；
  ③ 两处注释同步（`ForkedJvmVectorQaWorker` 416 → **418**、`VectorQaWorkerMain` **+1**：
  「双保险」从「刻意未装」改成「V8b 起已装，落点在 `VectorQaMaintenance`」）。
- **自己撞出的一条竞态**（与 V8 修掉的 `InProcessVectorQaWorker.alive()` **同一族**）：
  `cancelAllInFlight()` 最初写成 `if (active != null && !active.finished) { await(exited, …) }`，
  而 `finishRun` 是**先**置 `finished = true`、**再**写终态、**最后**才落闩 ⇒ 子进程「一发 SIGTERM
  就退」时，waiter 线程可能抢在 `cancelTaskWork` 返回之前把标志置上，于是**整段等待被跳过**、
  方法在终态落盘之前就返回。表现是 `expected "cancelled" but was "queued"`，而且
  **只在与别的测试类同 JVM 跑时稳定复现**（单独跑 7/7 绿；加一行 `System.out` 打印也绿）
  ⇒ 典型的「靠竞态才红」。修法：判据一律挂**闩**——
  `if (active != null && !await(active.exited, KILL_WAIT_MILLIS))`。
  ⇒ **纪律**：`finished` 是「已经开始收尾」，`exited` 才是「收尾完了（含落盘）」；
  要等**盘上终态**就必须等闩，不能看标志。⚠ `deleteTaskFully` 里那个同款写法照不到这个竞态，
  因为它传 `deleted=true`，`finalizeRun` 一进来就 return（根本没有终态要等）。
- **反向验证 17 处** → **16 RED + 1 GREEN**。对那条 GREEN（`M07`「去掉『只取消一次』的闸门」）
  的处置**不是补断言、也不是判 ⓒ**，而是**把被变异的那段代码删掉**：
  `cancelAllInFlight()` 本身就是幂等的（第二路进来时两条队列已空、`runActive` 已清 ⇒ 返回 0 ⇒
  连日志都不打），闸门没有收益，反而留一个洞——两路之间新排进来的作业会**永远没人取消**，
  正好留下本类要消灭的那个孤儿。删掉后 `M07` 与随它一起消失的 `M09`（闸门的复位）
  两个变异面**已消除**（`--preflight` 报 `ANCHOR-BAD count=0`）⇒ 收尾口径
  **15 RED + 2 处变异面已消除**（`M04` / `M08` 在删闸门后复跑**仍 RED**）。
  ⇒ **新增一种 GREEN 的处置次序**：先问「这段代码能不能干脆不要」（变异面消除），
  再考虑「补一条断言把它钉住」。
- **累计 1020 → 1037 处**（**988 RED + 35 ⓒ + 8 ⓓ + 5 处变异面已消除 + 1 处变异体自身编译不过**），
  「跑绿先怀疑夹具」累计 **155 → 156**；台账 **#273–#274**，见 `docs/03-parity-testing.md` **§3.40**。
- ⚠ **harness 事故第五次**（同 V6/V8 那三次的根因）：改了被扫源文件之后**忘了刷新
  `/tmp/v8b/backup/`** ⇒ 复跑时 harness 的 `finally` 把**带闸门的旧版**还原回工作区，
  两条判定作废、工作区被静默回退（靠 `md5sum` + `grep -c cancelRan` 才发现）。
  纪律重申：**改完被扫源文件立刻刷新备份并核 md5**；复跑前先 `--preflight`
  （锚点计数会当场暴露「文件不是你以为的那一版」）。
- **测试**：新增 `VectorQaMaintenanceTest`（**9 例 / 443 行**，Java-only）——hook 真的注册进 JVM
  （`removeShutdownHook` 返回 `true` 才算数）+ 重复 `start()` 只装一次 + `stop()` 真的摘掉 +
  hook 体自己会取消 + SIGTERM 就退（且**等到盘上 `cancelled` 落定**才返回）+
  无视 SIGTERM 升级 SIGKILL（**实测等满 5 s**）+ 排队作业立刻落 `cancelled` 且**永不启动**
  （**跨两个任务**，否则「按 taskId 逐个取消」退化成只跑一轮）+ 向量化作业只置标志（协作式，
  本进程线程没有 SIGKILL 可用）+ 两路撞车只取消一次 + `stop()`→`start()` 之后 hook 重新装上；
  `ServerConfigurationWiringTest` 补 **2 条断言**（`initMethod` 那次 `start()` 真把 hook 挂上了 JVM +
  线程名钉死字面量）⇒ **例数不变**。
  `mvn -B -o test` **BUILD SUCCESS**：core **133** 类 / **1399** 例 + server **46** 类 / **578** 例
  = **179 类 / 1977 例**；语料漂移门禁 → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**；
  ⚠ **零语料改动** ⇒ 三份 golden 的 md5 **逐字未变**（连续第二个「一行 golden 都没动」的批次）。
- **仍要在宿主机验的**（沙箱禁绑端口 ⇒ 起不了真服务）：`kill -TERM` 父进程 → 子进程 ≤5 s 消失 +
  盘上 `cancelled` + 一行「关停：已取消在跑/排队作业 N 个」；`kill -9` 父进程 → 子进程靠轮询父 PID
  自己退（码 **2**）、重启后收敛成 `interrupted`「质检过程中服务重启了，请重新发起」。
  逐步命令见 **`V9-host-runbook.md` §5**（那份手册是 V9 在宿主机上的施工图）。

**V8c 已交付（Spring 注册路径面 = 真机冒烟撞出来的第一条 bug，2026-11-13）**

- **起因**（V9 宿主机冒烟第①步）：fat jar 起在 `PORT=3100`，`GET /api/vector-qa/env` 返回
  **404 `ORG_GRAPH_ROUTE_NOT_FOUND`**、服务端日志 `No mapping for GET /api/vector-qa/env`；
  而打**双前缀** `/api/vector-qa/api/vector-qa/env` 反而能命中 router（返回 `VECTOR_QA_NOT_FOUND`）
  ⇒ 一眼就知道是**注册路径拼错了**，不是网关分流的问题。
- **根因**：`VectorQaController` 类级 `@RequestMapping(VectorQaRouter.PREFIX)`（= `/api/vector-qa`）
  + 方法级 `@RequestMapping({"/api/vector-qa", "/api/vector-qa/**"})` ⇒ Spring 把两级**拼接**
  （不是覆盖）成 `/api/vector-qa/api/vector-qa/**` ⇒ **19 个端点在真机上全部 404**。
  而 404 的壳之所以长得像「前缀被 org-graph 吃了」，是因为工程设了
  `spring.mvc.throw-exception-if-no-handler-found: true` + `spring.web.resources.add-mappings: false`
  ⇒ 未匹配路径统一由 `GlobalExceptionHandler` 答 `ORG_GRAPH_ROUTE_NOT_FOUND`（全工程只有这一个 404 壳）。
- **改法**：方法级只写**相对**路径 `@RequestMapping({"", "/**"})`（`""` = 前缀本身、
  `"/**"` = 前缀下所有子路径）⇒ 拼出来正好 `{"/api/vector-qa", "/api/vector-qa/**"}`。
  `VectorQaController` **104 → 119 行**（+15 全是类注释里那段「拼接不是覆盖」的警示）。
  ⚠ 全工程扫过同类错（类级与方法级都写绝对路径的）**只有这一处**：`OrgGraphController` 的 52 个、
  `AuditStreamController`、`GraphBuilderToolsController`、`HealthController` 都是相对路径。
- ⚠ **它逃过了 V7 / V8 / V8b 三轮全绿**（`1977 例` 也没发现）：L 段那 **182** 例 golden 与
  `VectorQaControllerTest` 的 **8** 例驱动的都是**直接构造**的 `VectorQaHttpRequest`
  （喂给 `router.handle(...)`），**绕开了 Spring 的注册与派发**；`ServerConfigurationWiringTest`
  只断 Bean 存在、不断路径 ⇒ 三层都照不到。⇒ **新立纪律「注册面也是被测面」**：
  注解拼出来的路径必须有测试钉住（台账 **#276**）。
- **测试**：新增 `VectorQaControllerMappingTest`（**6 例 / 341 行**，Java-only）——用 Spring 自己的
  `RequestMappingInfo.combine` 把两级注解拼一遍并断言结果（`PathPatternParser` 与 `AntPathMatcher`
  两种策略都钉）、**真起** `RequestMappingHandlerMapping` 把 **19** 条端点逐个 `getHandler`、
  `OPTIONS` 三发（裸前缀 / `tasks` / 深路径）⇒ 204 + 三条 CORS 头 + 空体 + 无 `Content-Type`、
  裸前缀的 404 壳逐字是 `VECTOR_QA_NOT_FOUND`、前缀外 6 条一条都不吃；
  期望值一律写**字面量**（`"/api/vector-qa"` / `19`，**不引** `VectorQaRouter.PREFIX`）。
- **反向验证 4 处 → 4 RED**（`M01` 改回 V7 的双前缀写法 **6 红** / `M02` 去掉 `""` **1 红** /
  `M03` 降级 `/*` **3 红** / `M04` 删类级 **2 红**），无 GREEN、无 ⓒ/ⓓ；
  ⚠ `M01` 跑时既有的 `VectorQaControllerTest` **8 例全绿** ⇒ 逃逸路径**当场坐实**。
  **累计 1037 → 1041 处**（**992 RED + 35 ⓒ + 8 ⓓ + 5 处变异面已消除 + 1 处变异体自身编译不过**），
  「跑绿先怀疑夹具」累计**仍 156**（本轮 **0** 条 GREEN）；台账 **#276–#278**，
  见 `docs/03-parity-testing.md` **§3.41**。
  `mvn -B -o test` **BUILD SUCCESS**：core **133** 类 / **1399** 例 + server **47** 类 / **584** 例
  = **180 类 / 1983 例**；语料漂移门禁 → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**；
  ⚠ **零语料改动** ⇒ 三份 golden 的 md5 **逐字未变**（连续第三个「一行 golden 都没动」的批次）。
- ⚠ **顺带实测出一条已知分歧（本轮刻意不修，台账 #277）**：带 `Origin` +
  `Access-Control-Request-Method` 的**浏览器真预检**被 Spring 的 `AbstractHandlerMapping`
  换成 `PreFlightHandler`、并由插在**第 0 位**的 CORS 拦截器直接答 **403 `Invalid CORS request`**
  （工程里没有任何 `CorsConfiguration` / `@CrossOrigin`）⇒ **到不了** `dispatch`，
  而 Node 对同一发是 **204 + 三条 CORS 头**。**影响面很窄**：**同源部署不受影响**
  （nginx 同时发前端 + 代理 `/api`，浏览器不发预检）、`curl -X OPTIONS`（不带 `Origin`）也不受影响
  ⇒ 手册 §6 的冒烟第②步照过；**只有跨域前端会被浏览器挡住**。要逐字节对齐 Node 得新开一批
  （加一个只拦 `/api/vector-qa/*` 的 `Filter`）⇒ **先请确认前端是否同源**。
  （✅ **已由 V8d 关闭**：用户拍板**同源部署**，`Filter` 也照样加了 ⇒ 真预检现在也是 204 + 三条头，见下面那块。）
- ⚠ **收尾门禁又扫出三处「现值位置」的旧账面（台账 #278，都是历轮漏改、不是本轮新错）**：
  `README` 目录树的 server 测试类 **45 → 47**（错了整整一个批次）、`docs/04` §3 的 `mvn -B test`
  命令注释 **46 类 / 1977 例 → 47 类 / 1983 例**（与它**正下方 17 行**的「验证状态 1983/180」
  自相矛盾）、`docs/03` §1「三层验证」表的 L1 载体 **115 / 40 → 133 / 47**（错了约 **4** 个批次）。
  ⇒ **新立收尾纪律**：门禁里加一条「**扫现值位置**」——目录树 / 命令注释 / 方法论表这三类最容易漏，
  因为批次收尾时手上只有「批次段落 + 验证状态块」。
- ✅ **宿主机复验已过（2026-11-13，用户重打包后实测）**：`mvn` **180 类 / 1983 例**全绿、
  fat jar **45MB** 构建成功、`/healthz` **200**、第①步 `GET /api/vector-qa/env` **200**、
  404 壳 / 413 壳 / tasks 列表全部对上契约。⚠ 但**第②步 `OPTIONS` 的形状不对**（200 + `Allow`）
  ⇒ 由 **V8d** 接手，见下面那块。

**V8d 已交付（Servlet 派发面 = 宿主机复验 V8c 时撞出来的第二条 bug，2026-11-13）**

- **起因**（用户在宿主机复验 V8c）：重打包后 `mvn` **180 类 / 1983 例**全绿、`GET /api/vector-qa/env`
  已 **200**、404 壳 / 413 壳 / tasks 列表全部对上契约；但**无 `Origin` 的 `OPTIONS /api/vector-qa/tasks`
  返回 200 + `Allow`**（Spring 的默认处理截胡，请求**没进** router），而契约要
  **204 + 三条 CORS 头 + 无 `Content-Type`**；带 `Origin` + `Access-Control-Request-Method` 的
  **真预检**返回 **403**（Spring 的 CORS 拦截）。
- **根因**（字节码级实测，spring-webmvc **6.1.14**；**两条「只改注解」的路都不通**）：
  ① 方法级 `@RequestMapping` **不写** method 列表时，`RequestMethodsRequestCondition.getMatchingCondition`
  有一条硬编码（`methods.isEmpty() && "OPTIONS".equals(method) && dispatcherType != ERROR` ⇒ **返回 null**、判不匹配）
  ⇒ `RequestMappingInfoHandlerMapping.handleNoMatch` 把这一发交给 Spring 自己的 `HttpOptionsHandler`，
  答 **200 + `Allow: GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS` + `Accept-Patch:`**，`dispatch` **一次都不跑**；
  ② 写全 method 列表（含 `OPTIONS`）**能**进 `dispatch`，但 `FrameworkServlet.doOptions` 在 `processRequest`
  之后还有一步「响应里**没有** `Allow` 就再跑一遍 `HttpServlet.doOptions`」⇒ 被补一条
  `Allow: GET, HEAD, POST, PUT, DELETE, OPTIONS, TRACE, PATCH`，违反「**正好三条头**」。
  ⚠ 顺带排掉一个嫌疑：Boot 的 `WebMvcProperties.dispatchOptionsRequest` 缺省实测就是 **true**
  （`javap -c` 看到 `iconst_1`）⇒ **不是** `spring.mvc.dispatch-options-request` 的问题。
- **改法**：新增 `server/web/VectorQaOptionsFilter`（**108 行**，`extends OncePerRequestFilter`），
  在进 `DispatcherServlet` **之前**把这一发交回 `VectorQaRouter`。四条口径：**不抄一份头**
  （状态码与三条头全部来自 `router.handle` 的捕获结果，再由 `VectorQaController.write` 誊回容器）/
  **不读请求体**（`body` 恒 `null`，对位 Node 在 `parseBody` 之前就 `writeHead`）/
  **只拦这一条前缀**（`shouldNotFilter` 双重把关：方法必须是 `OPTIONS`、路径必须在前缀下；
  判定与 router **同口径**——未解码的 `getRequestURI()`、不剥 `context-path`）/
  router 说不管就 `chain.doFilter` 交回宿主（= Node 的 `return false`）。
  装配成 `GraphBuilderServerConfiguration` 的**第 27 个** `@Bean @ConditionalOnMissingBean`
  （Bean 名 `vectorQaOptionsFilter` = 覆盖点，只依赖 `VectorQaRouter`）⇒ `@Bean` **26 → 27**、
  Bean 覆盖点 **24 → 25**（vector-qa **7 → 8**）、端点数仍 **19**；
  `VectorQaController` **119 → 124**（抽出 `urlOf`，controller 与 filter 共用同一份 URL 拼法）。
- ✅ **台账 #277 / `docs/05` §12 的 R10 就此关闭**：Filter 跑在 Spring 的 CORS 层**之前**
  ⇒ 带 `Origin` 的**真预检**也是 **204 + 那三条**，与 Node 逐字相同。用户已拍板**同源部署**
  ⇒ **不需要**配 allowed origins（那三条是 golden 里的固定值，不按 `Origin` 算）；
  另一条路（注册 `CorsConfiguration` 让 Spring 自己答）刻意**没走**——那会是 **200** +
  多出 `Vary` / `Access-Control-Max-Age`，**不是** Node 的形状。
- ⚠ **它同样逃过了 `1983 例` 全绿，而且比 V8c 那条更深一层**：V8c 的 `VectorQaControllerMappingTest`
  只起 `RequestMappingHandlerMapping`、**没有** `DispatcherServlet` ⇒ 钉得住「注册面」、
  钉不住「Servlet 派发面」；更要命的是 `getHandler` 对这一发返回的**也是** `HandlerMethod`
  （bean 换成了 `HttpOptionsHandler`）⇒ V8c 那条 `isInstanceOf(HandlerMethod.class)` 是**假保险**、
  绿了三轮。本轮**一并修掉**（改成断 `getBeanType().getSimpleName()`），并把
  `crossOriginPreflightNeverReachesDispatch` 的定位从「钉一条已知分歧」改成
  「钉 **Spring 那一层的原始行为** = Filter 被摘掉 / 被宿主覆盖时的**报警器**」。
  ⇒ **纪律再补一条：注册面对了 ≠ Servlet 派发面对了**（台账 **#279**）。
- **测试**：新增 `VectorQaOptionsFilterTest`（**9 例 / 310 行**，Java-only）——前缀内四发
  （裸前缀 / `tasks` / 深路径 / `env`）⇒ **204** + `containsExactlyElementsOf` **正好三条头（含插入序）**
  + 空体 + 无 `Content-Type` + `chain.doFilter` **0 次**；真预检同形；六种别的方法与前缀外五发
  （`/api/org-graph/save`、`/api/vector-qa-x`、`/api/vectorqa/tasks`、`/`、`/healthz`）一律放行且
  `isSameAs(request)`；`Host: %zz` ⇒ router 说不管 ⇒ 交回 chain、一个头都不写；**1MB** 体不被缓冲；
  两例**真起 `DispatcherServlet`**（`@EnableWebMvc` + `setDispatchOptionsRequest(true)` +
  `setThrowExceptionIfNoHandlerFound(true)`）分别钉「没 Filter = **200 + `Allow`**、`dispatch` 不跑」
  与「串上 Filter = **204 + 三条头**、没有 `Allow` / `Accept-Patch`」；反射钉它是第 **27** 个 `@Bean`。
  `ServerConfigurationWiringTest` 那条装配用例从**六个** Bean 扩到**七个**（含 `filter.router()`
  与容器那份 router `isSameAs` ⇒ 「委托而不是抄一份」在装配面也被钉住，例数仍 **8**）。
- **反向验证 8 处 → 8 RED**（`M01` `shouldNotFilter` 恒 false **1 红** / `M02` 去掉「必须是 `OPTIONS`」那一半
  **1 红** / `M03` 命中后永远交回 chain **4 红** / `M04` 改 router 里那条头的值 **3 红、且三个测试类都红**
  ⇒ **坐实「委托而不是抄一份」** / `M05` `body` 不再恒 `null` **1 红** / `M06` 去掉 `@ConditionalOnMissingBean`
  **1 红** / `M07` `underPrefix` 放宽成 `startsWith(PREFIX)` **1 红**（⚠ **只有直断那颗钉子红**、
  循环那层照不到 ⇒ 「同一条性质要挂两个观测点」）/ `M08` 去掉裸前缀那一支 **3 红**），
  无 GREEN、无 ⓒ/ⓓ；跑了两轮、第二轮对**最终**源码。
  **累计 1041 → 1049 处**（**1000 RED + 35 ⓒ + 8 ⓓ + 5 处变异面已消除 + 1 处变异体自身编译不过**），
  「跑绿先怀疑夹具」累计**仍 156**（本轮 **0** 条 GREEN）；台账 **#279**，
  见 `docs/03-parity-testing.md` **§3.42**。
  `mvn -B -o test` **BUILD SUCCESS**：core **133** 类 / **1399** 例 + server **48** 类 / **593** 例
  = **181 类 / 1992 例**（`01:10`）；语料漂移门禁 → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**；
  ⚠ **零语料改动** ⇒ 三份 golden 的 md5 **逐字未变**（连续第四个「一行 golden 都没动」的批次）。
- ⚠ **收尾门禁又扫出五处「现值位置」的旧账面（台账 **#280**，⚠ 都是**本轮**漏改、不是历轮遗留）**：
  `docs/05` §8.1 那条长 bullet 的**中段**仍写「server 已落地实测 **5175** 行（V7 的 **11** 个 **3754**）/
  全域合计 **16580** 行 / **51** 个类 / `web/` 那五个类合计 **437** 行」，而**同一条 bullet 的开头**已按 V8d
  改成 **74160** / **2.85×** / 那 **12** 个类 **3867** / **4044 ≈4.1×** ⇒ **自相矛盾**；本文件的 Phase 4
  规模块也还写「+ **V7 的 11 个 3754 行**」（716 + 705 + 3754 = **5175** ≠ **5288**）。已据实改成
  **5288 / 12 个 3867 / 16693 / 52 个类 / 457 行** ⇒ **纪律再补三条**：① 长 bullet 要**整条读完**
  （只 `grep` 计数词扫不到中段）；② 门禁的**旧值清单**每批要把**上一批的现值**追加进去；
  ③ 写下「每一个合计数都已回填」这种**全称断言**，收尾时必须**把加法真加一遍**。
- ⚠ **运维口径**：宿主若**覆盖** `vectorQaOptionsFilter`（比如平台自带统一 CORS 网关），
  `OPTIONS` 会退回 `DispatcherServlet` 那条路 ⇒ 现象是 **200 + `Allow`**、不是 204
  （`docs/04-integration-guide.md` §4 与 `V9-host-runbook.md` §10 都记了这条排查）。
- **仍要在宿主机验的**：重新 `mvn -B -o -DskipTests package` 出 fat jar（≈**45 MB**），
  照 **`V9-host-runbook.md` §1**（含 **3b** 步 `javap` 验两级注解、**3c** 步 `unzip -l` 验
  `VectorQaOptionsFilter.class` 在包里）起服务、**§6** 跑冒烟——
  第①步 `GET /api/vector-qa/env` **200**、第②步 `OPTIONS /api/vector-qa/tasks`
  **204 + 三条头且无 `Allow` / `Accept-Patch`**、带 `Origin` 的真预检也是 **204**。
  （✅ **已由 V8e 复验通过**：`OPTIONS` 两发都是 **204 + 三条头**、逐字对上；冒烟 ①–⑨ 与 §5.1 / §5.3
  关停面也全过，只剩下面这两条新撞出来的偏差。）

**V8e 已交付（wire 面 + 关停日志面 = 宿主机复验 V8d 时撞出来的第三、第四条真 bug，2026-11-13）**

- **起因**（用户在宿主机重打包复验 V8d）：`OPTIONS` 修复**确认通过**（无 `Origin` 与带 `Origin` 的
  真预检都是 **204 + 三条头**、逐字对上），冒烟 ①–⑨ 基本全过（`/env` `enabled:true`、404 壳 / 413 壳、
  上传落盘、`config` 的 dryRun 五键序、bge-m3 真向量化到 `ready`、`runs` 秒级 `done`、RunDetail 末尾
  `progress` + `position`、items 分页壳六键、export 的 RFC5987 + BOM 一次 + CRLF、matrix 流式
  `Content-Length=1263`、clone / delete），§5.1 优雅关停与 §5.3 硬杀也都 ✅
  （SIGTERM → 12 s 内父子全退、盘上 `cancelled` + `已取消` + 无 `pid` 键；`kill -9` → worker ≤3 s 自退、
  重启后 `StartupReconciler` 收敛成 `interrupted`「质检过程中服务重启了，请重新发起」逐字对上）。
  但撞出**两条偏差**：① CSV 下载的 wire 上是 `Content-Type: text/csv;charset=utf-8`
  （**分号后没有空格**），契约要 `text/csv; charset=utf-8`；② §5.1 关停时 stdout 里**没有**那行
  「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」，整个日志文件**无任何 shutdown 痕迹**
  （行为全对，只有日志缺失）。
- **根因 A（⚠ 与用户给的猜测不同）**：源码字面量**本来就是对的**，而且**已经在走 `setHeader`**
  ⇒ 换成 `setHeader/addHeader` 救不了。Tomcat 对 `Content-Type` 有**特例**：它把这个头**解析**成
  `contentInfo`（媒体类型 + charset 两段），提交响应时再**重新序列化**写回头表 ⇒ 空格被吃掉。
  探针实测（tomcat-embed-core **10.1.31**）**四条标准 API 全部归一化**：`setContentType` / `setHeader` /
  `addHeader` / 小写 `content-type` ⇒ `getContentType()` 一律 `text/csv;charset=utf-8`，
  而且此刻 `MimeHeaders` 里**根本没有**这个头、`getHeader("Content-Type")` 返回 `null`。
  输入侧各种变体（`charset =utf-8` / `charset= utf-8` / `CharSet` / 加引号 / 尾空格 / `text/csv ;` /
  重复 charset）**一个都救不回来**；唯一原样保留的是 charset 参数**不被识别**的情况
  （`text/csv; x= charset=utf-8`）⇒ **纯 Servlet API 表达不出带空格的字面量**。
  Node 侧 `routes/vector-qa.js:829`（export）与 `:841`（matrix）都是
  `res.writeHead(200, {'Content-Type': 'text/csv; charset=utf-8', …})` ⇒ 逐字上 wire。
- **修法 A**：新增 `server/web/ContentTypeWriter`（**155 行**，**全程反射、一个
  `org.apache.catalina.*` 都不 import**）——① 先走标准 `setHeader`（charset 照常登记，
  `getCharacterEncoding()` 不失真）；② 字面量与 `getContentType()` 逐字相同就**短路**返回
  （JSON 那条与全部 Mock 场景 ⇒ **零行为变化**，这就是既有 1992 例不受影响的原因）；
  ③ 否则剥 `ServletResponseWrapper` 链 → `ResponseFacade#response`（反射那个 `protected` 字段）→
  `getCoyoteResponse()` → `getMimeHeaders()`，**先 `setContentType(null)` 清空 connector 与 coyote
  两侧的 `contentInfo`**、再 `setValue("Content-Type").setString(字面量)`。
  ⚠ 第 ③ 步里「清 `contentInfo`」**不能省**：`Http11Processor.prepareResponse`（字节码偏移 **223–243**）
  的规则是「`coyote.getContentType() != null` 就 `mimeHeaders.setValue("Content-Type").setString(它)`」，
  而 `setValue` 是**覆盖** ⇒ 只补写头表会被原样盖回去（探针第 ④ 组实证）。
  反射任何一步失败都**静默降级**成「保留容器归一化后的值」——绝不让响应少一个 `Content-Type` 头
  （少一个空格 vs 少一个头，后者才是事故）。接入点两处：`VectorQaController.write`
  （循环里用 `equalsIgnoreCase` 认出 `Content-Type` 改走它，其余头照旧）与 `AuditStreamController`。
- ⚠ **顺带修掉同族的第三处**：`AuditStreamController` 的 `text/event-stream; charset=utf-8`
  （org-graph 的 SSE，批次 3E-2）在真机上**同样少一个空格**；它既有的钉子只在 Mock 层
  （`AuditStreamRoutes` / `AuditStreamEndpointTest`）⇒ **照不到**。现在两处共用同一个 helper。
- ⚠ **同族的第四处刻意没修（记为遗留）**：`GraphBuilderToolsController` 的
  `application/json; charset=utf-8`（`POST /api/graph-builder/tools/node-review`）走的是
  `ResponseEntity`，要修就得像 `AuditStreamController` 那样改成自己写 `HttpServletResponse`，
  正文的序列化路径会从 `MappingJackson2HttpMessageConverter` 换成手写 ⇒ 牵连面比这个空格大得多。
  它那条 javadoc 原本还写着「既然能一字不差就一字不差」——**这句话在真机上是假的**，
  已据实纠正（纯 javadoc，**零行为变化**）。
- **根因 B（⚠ 与用户给的猜测不同）**：**不是** logback 没注册 shutdownHook / 没 flush。
  `VectorQaLogSink.SYSTEM` 走的是 `System.Logger`，而 JDK 的 `System.Logger` 由
  `sun.util.logging.internal.LoggingProviderImpl$JULWrapper` 实现 ⇒ **两跳**
  `System.Logger → JUL → SLF4JBridgeHandler → logback`；而 `java.util.logging.LogManager`
  **自己**注册了一个关停钩子（`LogManager$Cleaner`），JVM 关停时它先 `reset()` 掉**所有** JUL handler
  ⇒ **桥被拆**。探针实测（run1/2/3 各 3 次 + run4/5 各 2 次，全部一致 ⇒ **不是竞态偶发**）：
  运行期 JUL 根 handler = `1[org.slf4j.bridge.SLF4JBridgeHandler]`，**关停时刻 = `0[]`**；
  于是关停时刻 `System.Logger` 那两条**全丢**（3/3 次），而**同一时刻直接走 SLF4J 的那条每次都落盘**
  （`vector-qa-shutdown` 与 `SpringApplicationShutdownHook` 两个线程都落）；
  `logging.register-shutdown-hook` 开关**两种取值下结论相同**。两条关停路径
  （我们自己的 hook 与 Spring 的 `destroyMethod`）在关停时刻 `jul` 都是 `0[]` ⇒ **两条路都会丢**。
- **修法 B**：`VectorQaLogSink.SYSTEM` 从 `System.Logger` 换成 **SLF4J**
  （`LoggerFactory.getLogger`），**logger 名保持 `com.graphbuilder.server.vectorqa` 这个字面量**
  ⇒ 运行期的输出形状与级别过滤（`logging.level.com.graphbuilder`）逐字不变，宿主按名字配的
  appender 也不用改。⚠ **core 侧的 `System.Logger` 一律不动**（core 零第三方依赖这条线要守）；
  其它 server 类（`AuditStreamService` / `DeployService` / `SshTunnels` / `MinaSshTunnelTransport`）
  也用 `System.Logger`，但都**不在关停路径**上 ⇒ 刻意不动，只在文档里记这条通用陷阱。
- ⚠ **两条都逃过了 `1992 例` 全绿，而且原因各不相同**：Bug A 是因为既有测试**全跑在
  `MockHttpServletResponse` 上，而 Mock 不归一化** ⇒ 字面量在单测里「看起来一直是对的」；
  Bug B 是因为既有测试**全把 sink 换成收集器** ⇒ 「走哪个日志框架、关停时能不能落盘」一例都没经过。
  ⇒ **纪律再补两条：① wire 面 ≠ 容器 API 面（容器会重新序列化 `Content-Type`，Mock 照不到）；
  ② 关停路径上别用 `System.Logger`**（台账 **#281** / **#282**）。
- **测试**：新增 `ContentTypeWriterTest`（**9 例 / 317 行**，Java-only）——真 connector `Response` +
  `ResponseFacade` + `setCoyoteResponse(new org.apache.coyote.Response())`，**不绑端口**；
  按 `Http11Processor.prepareResponse` 的规则把它投影成「wire 上的值」再断言（这就是用户要的
  「直接断言最终写到 wire 上的头字面量」）。含**根因对照组**（只用 `setHeader` ⇒ wire 是
  `text/csv;charset=utf-8`，钉住「不是我们抄错字面量」）、剥两层 `HttpServletResponseWrapper`、
  「非 Tomcat 的归一化容器」⇒ 不抛且头还在、其它头的名字/值/相对次序与 `Content-Length` 一概不碰，
  以及**两个真端点的端到端**：`VectorQaController.write` 的 CSV 下载与 `AuditStreamController.auditStream`
  的 SSE（正文那一面由 `BodyCapturingResponse` 接走，因为裸 connector Response 没有 `OutputBuffer`）。
  新增 `VectorQaLogSinkTest`（**4 例 / 149 行**，Java-only）——logback `ListAppender` 挂在**字面量**名上，
  根因那颗把 JUL 根 handler **全摘掉**复现关停时刻（`@AfterEach` 复原），旧实现在这一例上必红；
  另钉 `{}` / `{0}` 逐字透传与 `stackTraceOf` 的第一行形状。
  `ServerConfigurationWiringTest` 补 1 条断言钉「注册表拿到的 `logSink()` 就是 `VectorQaLogSink.SYSTEM`」
  （例数仍 **8**）。
- **反向验证 12 处 → 12 RED**（`M01` 去掉短路 **1 红**（JSON 那条的 `contentInfo` 被清）/
  `M02` 去掉 `setContentType(null)` **4 红** / `M03` `mimeHeadersOf` 恒 `null` **5 红** /
  `M04` `write` 退回「所有头一律 `setHeader`」 **1 红** / `M05` SSE 退回 `setHeader` **1 红** /
  `M06` `SYSTEM` 改回 `System.Logger` **3 红** / `M07` logger 名换成另一个字面量 **1 红**
  （⚠ 靠 logback 的**父 logger 追加性**，那颗 `getLoggerName()` 断言是唯一观测点）/
  `M08` 改写那行关停日志的文案 **6 红** / `M09` 去掉标准路径那一发 `setHeader` **5 红、两个测试类都红**
  ⇒ 坐实「降级也不能丢头」/ `M10` `unwrap` 不剥壳 **3 红** / `M11` 去掉 `ResponseFacade` 的字段回退
  **5 红**（真机上 Spring 交进来的正是门面）/ `M12` 反射不 `setAccessible` **5 红**），
  无 GREEN、无 ⓒ/ⓓ。⚠ `M07` 第一版写成 `VectorQaLogSink.class.getName()`，接口内自引用触发
  **类初始化失败**（`NoClassDefFoundError`）⇒ 6 红 7 错但**红的理由不对**，已换成「另一个字面量」重跑。
  **累计 1049 → 1061 处**（**1012 RED + 35 ⓒ + 8 ⓓ + 5 处变异面已消除 + 1 处变异体自身编译不过**），
  「跑绿先怀疑夹具」累计**仍 156**（本轮 **0** 条 GREEN）；台账 **#281–#283**，
  见 `docs/03-parity-testing.md` **§3.44**。
  `mvn -B -o test` **BUILD SUCCESS**：core **133** 类 / **1399** 例 + server **50** 类 / **606** 例
  = **183 类 / 2005 例**（`01:00`）；语料漂移门禁 → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**；
  ⚠ **零语料改动** ⇒ 三份 golden 的 md5 **逐字未变**（连续第五个「一行 golden 都没动」的批次：
  wire 头的形状与日志文案在 Node 侧的对位物**早在 golden 里**，本轮改的是「谁在哪一层写出去」）。
- ⚠ **收尾门禁又扫出一处「现值位置」的旧账面（台账 **#283**，⚠ 是 **V8d** 漏改、不是本轮新错）**：
  本文件目录树里 `config/` 那行仍写「**26** 个 `@Bean`」，而 V8d 已经加了第 **27** 个
  （`vectorQaOptionsFilter`），同一份文件的 V8d 段落里也明写「第 **27** 个 `@Bean`」⇒ **自相矛盾**。
  ⇒ 这正是 **#280** 立的三条纪律里第 ①③ 条要防的形状：**长 bullet / 目录树要整条读完**，
  而且「`@Bean` 总数不变」这种**全称断言**收尾时必须真 `grep -c` 一遍。
- ⚠ **运维口径**：宿主若把容器换成 Jetty / Undertow（非 Tomcat）⇒ `ContentTypeWriter` 的反射
  **静默降级**，`Content-Type` 回到「少一个空格」（`docs/04-integration-guide.md` §4 与
  `V9-host-runbook.md` §10 都记了这条排查）。升级 Tomcat 若改了 `ResponseFacade#response`
  字段名或 `getCoyoteResponse()` 签名 ⇒ 同样降级，但 `ContentTypeWriterTest` 里那颗
  「真 connector Response」的用例会**红**，那就是钉子。
- **仍要在宿主机验的**：重新 `mvn -B -o -DskipTests package` 出 fat jar（≈**45 MB**），
  照 **`V9-host-runbook.md` §1** 起服务、**§6** 跑冒烟第 ⑦⑧ 步——
  `curl -sD- -o /dev/null …/tasks/:id/runs/:runId/details/:check/export` 的 `Content-Type`
  **分号后必须有那一个空格**；再照 **§5.1** 发一发 `SIGTERM`，确认 stdout 里出现
  「`[vector-qa] 关停：已取消在跑/排队作业 N 个`」那一行。

**V8f 已交付（关停双路径的并发面 = 宿主机复验 V8e 时撞出来的第五条真 bug，2026-11-13）**

- **起因**（用户在宿主机重打包复验 V8e，**三步全过**）：① `mvn -B -o -DskipTests package` 成功
  （**183 类 / 2005 例**全绿、fat jar **45 MB**）；② CSV 与 matrix 的 wire 头都是
  `text/csv; charset=utf-8`（**分号后那一个空格回来了**），BOM 一次 / CRLF / RFC 5987 回归无损，
  JSON 壳与 `OPTIONS` 的 `204 + 三条头`不受影响；③ §5.1 关停日志那一行**已落盘**
  （`VectorQaLogSink` 改走 SLF4J 生效），盘上 `cancelled` + `已取消` + 无 `pid` 键、子进程收干净。
  ⚠ 但同一轮撞出**第五条**：SIGTERM 时那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」
  打了**两行**——线程名分别是 `[tor-qa-shutdown]` 与 `[ionShutdownHook]`、**同一毫秒**，
  而手册 §5.1 的验收判据是「**一行**」。
- **根因（⚠ 这次用户的猜测是对的：确实是「两条路径都触发了取消 + 日志」）**：`VectorQaMaintenance`
  有**两条**关停路径——`start()` 装的 JVM shutdown hook（`vector-qa-shutdown`）与 Spring 的
  `@Bean(initMethod = "start", destroyMethod = "stop")`；真机 SIGTERM 下 Spring 自己的
  `SpringApplicationShutdownHook` 正在关上下文，两条路**同一毫秒并发**进来。而
  `VectorQaJobRegistry.cancelTaskWork(taskId, false)` 对**活跃**运行只置 `cancelled` 标志、
  **不清** `runActive`（清它是 waiter 线程在子进程退出**之后**的事）⇒ 两路**都**数到同一个作业、
  各返回 1、各打一行日志，还各发一发 `terminate()`、各等一轮 `KILL_WAIT_MILLIS`（**5 s**）
  ⇒ **关停墙钟可能翻倍**（取消本身幂等 ⇒ 盘上与子进程的**行为无害**）。
  ⚠ 更深一层：**V8b 当时写下的那条不变式是假的**——`VectorQaMaintenance` 的类注释原写
  「`cancelAllInFlight()` 天然幂等：第一路收完之后队列已空、`runActive` 已清 ⇒ 第二路返回 0、
  连日志都不打」，那句**只在顺序调用时成立**。旧测试 `hookAndDestroyPathDoNotCancelTwice`
  钉的正是**顺序**交错（`shutdownHook().run()` 跑完再 `stop()`）⇒ **9 例全绿照不到真机那个交错**，
  与 V8c / V8d / V8e 是**同一族**逃逸：「测试钉住一个交错，真机跑另一个交错」。
  向量化那一侧是**同一个形状**：`cancelTaskWork` 对活跃 embed 也只置标志、不清 `embedActive`。
- **修法**：在 `VectorQaJobRegistry` 里做**逐 job 认领**——`EmbedJob` / `RunJob` 各加一个
  `volatile boolean shutdownClaimed`，`cancelAllInFlight()` 在 `lock` 里先把每个 job 认领下来，
  **认领到的才取消、才等 `exited` 闩、才计数**，没认领到的**立刻返回 0**
  （于是调用方 `cancelled > 0` 那个判定让日志只打一行）。
  ⚠ **刻意不做「只取消一次」的一次性闸门**：闸门会留下 V8b 早就点出的那个洞——两路之间
  **新排进来**的作业永远没人取消。认领挂在 **job 对象**上 ⇒ 新作业是新对象、标志天然 `false`，
  后到那一路照样认领；`stop()` → `start()` 之后同理。唯一还会双计数的窄口是「**同一个** `taskId`
  在两路之间又排进一个**新**作业」，那时多打一行是**据实**的（已写进 javadoc）。
  ⚠ 新增私有 `releaseClaims(...)`：**只在半途抛 `RuntimeException` 时**回滚认领
  （认领了却没真取消 ⇒ 得把机会还给另一路，双保险不能少一重）。
  ⚠ `VectorQaMaintenance.cancelInFlight()` **仍不走 `synchronized`**：抢 `this` 的监视器会让后到那一路
  **阻塞着**等前一路把 5 s + 5 s 走完 ⇒ 关停墙钟翻倍；本轮只把那两处假 javadoc **据实纠正**。
  ⚠ `cancelTaskWork` **一行未动**（它是 golden 对拍面，`routes/vector-qa.js:552`），
  而 `cancelAllInFlight()` **零 golden 覆盖**（Node 侧无对位物）⇒ 改它不动语料。
- **测试**：`VectorQaMaintenanceTest` **9 → 11 例**（**零新增测试类**）。新增
  `hookAndDestroyPathRacingCancelOnlyOnce`——`CyclicBarrier` 让 hook 与 destroyMethod **同一毫秒**放闸，
  再用 `launcher.ignoreSigterm = true` 让 `runActive` **挂住**（子进程不退 ⇒ waiter 不清活跃位）
  ⇒ **确定性**复现真机那个交错；断 `signals` `containsExactly("SIGTERM","SIGKILL")`（不是各来一遍）、
  日志 `containsExactly` **一行**、盘上 `cancelled`、`runActive` 已清。新增
  `racingPathsClaimAnInFlightEmbeddingJobOnlyOnce` 是向量化那一侧的同款（**不吃那 5 s**；
  ⚠ `maintenance.start()` 刻意放在造任务**之前**，避开 `reconcileAll()` 的日志噪音，
  `containsExactly` 才干净）。顺序那颗的 `@DisplayName` 与注释、类 javadoc 第 5 条**据实纠正**。
- **反向验证 6 处 → 5 RED + 1 ⓒ**：`M01` 去掉 embed 侧的认领互斥 **1 红** / `M01b` 去掉 run 侧的
  （= **真机那个 bug 原样**）**1 红** / `M02`「不等认领、一律等活跃运行」**1 红** /
  `M03` 去掉 `cancelled > 0` 判定 **4 红** / `M05`「认领到了也不等 `exited` 闩」**5 红** /
  `M04` 去掉 `releaseClaims` 的回滚 ⇒ **GREEN**，记 **1 条新 ⓒ**（**无观测点**：要让 `cancelTaskWork`
  抛异常得往 store 做故障注入，而沙箱是 **root**、`chmod` 那套失效）。
  ⚠ `M01` **第一版也是 GREEN** ⇒ 按「GREEN 先怀疑测试面选窄」那条纪律补上 embed 那颗钉子才转红
  = 「**一个行为要两个观测点**」的又一次兑现。**累计 1061 → 1067 处**
  （**1017 RED + 36 ⓒ + 8 ⓓ + 5 处变异面已消除 + 1 处变异体自身编译不过**），
  「跑绿先怀疑夹具」累计 **156 → 158**；台账 **#284**，见 `docs/03-parity-testing.md` **§3.45**。
  `mvn -B -o test` **BUILD SUCCESS**：core **133** 类 / **1399** 例 + server **50** 类 / **608** 例
  = **183 类 / 2007 例**（`01:14`）；语料漂移门禁 → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**；
  ⚠ **零语料改动** ⇒ 三份 golden 的 md5 **逐字未变**（**连续第六个**「一行 golden 都没动」的批次）。
- ⚠ **收尾门禁又扫出一处「现值位置」的旧账面（台账 **#285**，⚠ 是 **V8e** 漏改、不是本轮新错）**：
  `docs/03-parity-testing.md:14` 的 **L1 载体**那一行仍写 server `src/test`「（**48** 个）」，
  而 V8e 已加了两个测试类 ⇒ 应是 **50**；**同一份文件**正下方 14 行的验证状态块写的却是
  `server **50** 类` ⇒ **自相矛盾**。⚠ 这是 **#278 同一处的第二次漏改**，而且 #278 立的那条
  `grep -rn "个测试类\|共 [0-9]* 用例"` **扫不到它**（这一行写的是「（**48** 个）」、**不带单位**）
  ⇒ 纪律再补一条：现值扫描要把「**（NN 个）**」这种不带单位的写法一起扫，
  或者每批把 §1 那张表的两个数按 surefire 复算值直接回填。
- **仍要在宿主机验的**：重新 `mvn -B -o -DskipTests package` 出 fat jar（≈**45 MB**），照
  **`V9-host-runbook.md` §5.1** 发一发 SIGTERM ⇒ 那行日志
  `grep -c '\[vector-qa\] 关停：已取消在跑/排队作业' <日志>` 应为 **1**（V8f 之前是同一毫秒的 **2**），
  且**关停墙钟不再翻倍**（只等一轮 5 s + 5 s，不是两轮）。

**V8g 已交付（取消对队列推进的原子性 = V8f 收尾自证时撞出来的间歇性失败，2026-11-13）**

- **起因**：V8f 收尾时在沙箱重跑定向门禁 `-Dtest=VectorQaMaintenanceTest`，**11 例里挂了 1 例**——
  `stopCancelsQueuedRunsAtOnceAndNeverLaunchesThem` 报 `expected: "cancelled" but was: "queued"`、
  整例耗时 **10.04 s**；单跑那 1 例 **0.379 s 全绿**，随后整类连跑 **10 次全绿** ⇒ **间歇性**（约 1/11）。
  ⚠ 三份源码与 V8f 收尾时**逐字节相同**（md5 对得上、mtime 也没动）⇒ 不是「改坏了」，
  是**一直存在**的竞态，只是这一次撞上了。
- **根因（与 V8f 同族：又是「取消」与「另一条线程」的交错）**：`cancelAllInFlight()` 当时的结构是
  「认领在 `lock` 里、按 `taskId` **逐个取消在锁外**」。取消活跃运行会让 waiter 线程走
  `finishRun` → `runActive = null` → **`pumpRuns()`**，于是**排队那条被提起来、还真启动了子进程**；
  而第二轮 `cancelTaskWork(第二条)` 若恰好在 `job.child` **还没赋值**那一刻看到它
  （`child` 是 `launcher.launch(...)` **返回之后**才写进 job 的）⇒ 置了 `cancelled` 却
  **一发 `terminate()` 都发不出去** ⇒ ① 关停期间**白起一个子进程**（真机上就是孤儿，
  只能靠 worker 的父 PID 看门狗自退）；② 盘上那条运行**永远停在 `queued`**
  （要等下次启动的 `StartupReconciler` 收敛成 `interrupted`）；③ 测试里 `awaitIdle` 空转满 **10 s**
  ——三条都与实测症状逐字对上。⚠ **Node 侧没有这个竞态**：单线程 ⇒ 那个取消循环天生原子，
  所以这一段又是 **Java 独有**的运维面（同 V8b 的「父死子亡」）。
  ⚠ V8b 那颗钉子（`assertThat(launcher.launches).containsExactly(active)`，断言「排队的作业不会被顺手启动」）
  **本来就是冲这个性质写的**，只是窗口只有几微秒 ⇒ 11 次里才撞上 1 次；**新钉把它放大成必然命中**。
- **修法**：把**认领 + 取消**并进**同一次** `synchronized (lock)`（`lock` 可重入，`cancelTaskWork`
  自己也要它；这一段里没有任何「等闩 / 等子进程」的动作 ⇒ 不会自锁），于是 waiter 卡在
  `finishRun` 的 `synchronized (lock)` 上，`pumpRuns()` 只会看到**已清空**的队列。
  ⚠ 真正要等子进程退出的那段（`await(active.exited, KILL_WAIT_MILLIS)` + 升级 SIGKILL）
  **刻意留在锁外**——挪进去就是自锁（waiter 拿不到 `lock` ⇒ `exited` 永远不落 ⇒ 白等 5 s + 5 s，
  变异 `G02` 实测 **5 红 / 整类 81 s**）。`VectorQaJobRegistry` **1265 → 1280**（+15 行，全是注释与缩进）。
  ⚠ `cancelTaskWork` 仍**一行未动**（golden 对拍面，`routes/vector-qa.js:552`），
  `cancelAllInFlight()` 仍**零 golden 覆盖**（Node 侧无对位物）⇒ **零语料改动**。
- **测试**：`VectorQaMaintenanceTest` **11 → 12 例**（**零新增测试类**，`541 → 580` 行）。
  新增 `cancellingTheActiveRunMustNotPumpTheQueuedOne`：给 `RecordingLauncher` 加一个
  `signalDelayMillis`（发完信号后**卡在调用方线程里** 400 ms），把那个「几微秒」的窗口放大成
  **必然命中** ⇒ 修前**确定性 RED**（实测 `launches` 里真的多出排队那条的 runId）、修后**确定性 GREEN**；
  另断 `signals` 只有一发 SIGTERM、两条运行都 `cancelled`、`runActive` 已清、`runQueue` 已空、
  日志仍是「2 个」。
- **反向验证 4 处 → 3 RED + 1 ⓒ**：`G01` 把取消循环挪回锁外（= V8f 的结构）**1 红**（就是新那颗）/
  `G02` 把等子进程那段也塞进锁里 **5 红** / `G03` 去掉 run 侧的认领互斥（V8f 的 `M01b` 在新结构里重跑）
  **1 红** ⇒ 证明这次重构**没把 V8f 的钉子弄松** / `G04` 去掉 `releaseClaims` 回滚 ⇒ **GREEN**，
  仍是那条**无观测点**的 ⓒ（与 V8f 的 `M04` 同一面）。**累计 1067 → 1071 处**
  （**1020 RED + 37 ⓒ + 8 ⓓ + 5 处变异面已消除 + 1 处变异体自身编译不过**），
  「跑绿先怀疑夹具」累计 **158 → 159**；台账 **#286**，见 `docs/03-parity-testing.md` **§3.46**。
  `mvn -B -o test` **BUILD SUCCESS**：core **133** 类 / **1399** 例 + server **50** 类 / **609** 例
  = **183 类 / 2008 例**（`01:16`）；语料漂移门禁 → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**；
  ⚠ **零语料改动** ⇒ 三份 golden 的 md5 **逐字未变**（**连续第七个**「一行 golden 都没动」的批次）。
- **仍要在宿主机验的**：**不需要新步骤**（这一面在沙箱里已**确定性**钉住，不依赖端口与真 SIGTERM）；
  重打包后照 **`V9-host-runbook.md` §5.1** 复验即可。⚠ 若想专门验这一面：起**两条**运行
  （一条活跃、一条排队）再 SIGTERM ⇒ 盘上**两条都应是 `cancelled`**、`pgrep -af VectorQaWorkerMain`
  应**看不到第二个子进程**（手册 §10 已加对应诊断行）。

**V8h 已交付（关停日志与 logging teardown 的先后顺序 = 宿主机复验 V8f/V8g 时撞出来的第六条真 bug，2026-11-14）**

- **起因**：用户在宿主机复验 V8f/V8g——**行为面全对**（作业真 `running` 时 SIGTERM ⇒ 父进程 12 s 内退出、
  盘上 run 落 `cancelled` + `已取消` + 无 `pid` 键、零孤儿子进程、重启 reconcile 正常），
  但那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」在 stdout 重定向文件里 `grep -c` = **0**，
  **整个关停阶段无任何日志输出**（V8e 那轮还能看到**两行**、V8f 之后变成 **0** 行），
  而手册 §5.1 的判据是**恰好一行**。用户提的两条猜测（「V8f 的逐 job 认领改造后日志路径没走到」/
  「logback 在 JVM 退出时没 flush」）**都被实证否证**：沙箱里真 JVM + 真 `SIGTERM` 探针的 trace 显示
  `logSink.info CALLED` **确实发生了**、`cancelled == 1`，而那行**没落到 stdout**
  ⇒ 不是「没写」，是「**写的时候接收方已经死了**」。
- **根因（发生顺序问题，不是门面选择问题）**：`logging.register-shutdown-hook` **缺省就是 `true`**
  （工程的 `application.yml` 里**没有**这个键 ⇒ 吃缺省），于是 `LogbackLoggingSystem.getShutdownHandler()`
  （字节码就是 **`LoggerContext.stop()`**）被挂进 Spring 自己的 `SpringApplicationShutdownHook.run()`，
  而那个 hook 是**三步顺序**的：① `contexts.forEach(this::closeAndWait)`（**同步**关上下文，
  `@Bean(destroyMethod = "stop")` 就跑在这一步**里面**）→ ② … → ③ `handlerActions.forEach(Runnable::run)`
  = **停日志系统**。⇒ **上下文一关完，logback 就死了**，那之后再写的日志一个字都落不了盘（不报错、静默丢失）。
  而 V8f 的**逐 job 认领**让 hook 那一路（`vector-qa-shutdown`，没有关上下文的开销、天生有 head start）
  **几乎总是先抢到**作业 ⇒ `stop()` 认领不到、数到 **0**、**毫秒级返回**（探针实测 **0.023 s**）
  ⇒ `context.close()` 立刻走完 ⇒ logback 在 **t+ε** 被停 ⇒ hook 那一路 **t+5 s**（真机 t+10 s）写的
  那行**落进死 appender**。⚠ **V8e 时看得见两行，恰恰是因为两路各跑完整一轮、`stop()` 把
  `context.close()` 阻塞了 ~10 s** ⇒ **V8f 修掉「两行」时顺手拆掉了这个隐性副作用**
  （同一处代码原来同时承担「去重」与「挡住 logging teardown」两个职责）。
- **修法（`VectorQaMaintenance` 加「关停轮次闩」，188 → 296 行）**：`roundLock` + `roundLatch` +
  `enterRound()` / `exitRound()` + 上界常量 `ROUND_JOIN_MILLIS = VectorQaJobRegistry.KILL_WAIT_MILLIS * 2 + 1000`
  ≈ **11 s**。**后到那一路必须 join 先到那一路的完整一轮（含日志语句本身）才返回** ⇒ `stop()` 把
  `context.close()` 挡住 ⇒ logback 还活着 ⇒ 那行**必然落盘、且只有一行**。三个要点：
  ① `enterRound()` **先换闩再 await**（反过来就会 await 到自己刚挂上去的那个闩）；
  ② `exitRound()` 的 `countDown` **刻意放在日志语句之后**（在 `finally` 里；挪到之前 = 变异 `H02` **RED**）；
  ③ join **有上界**、且 join 之后**仍跑自己那一遍** ⇒ 不重开 V8f 拒绝掉的「一次性闸门」那个洞
  （变异 `H03` 实测 **RED**：`startAfterStopReinstallsHookAndReArmsCancel:393`）。
  ⚠ `cancelInFlight()` **仍不走 `synchronized`**、`roundLock` 段内**绝不 await** ⇒ 无死锁；
  ⚠ `VectorQaJobRegistry` **一行未改**（md5 仍 `e5edf72c…`）；`VectorQaLogSink` **84 → 99** 全是注释
  （据实补上「换了 SLF4J 也**不**保证接收方那一刻还活着」那条边界）。
- **测试**：`VectorQaMaintenanceTest` **12 → 13 例**（**零新增测试类**，`580 → 642` 行）。新增
  `theLatePathMustNotReturnBeforeTheShutdownLogLineIsWritten`：给 `CollectingLogs` 加
  `enteredShutdownLine` / `logDelayMillis` 两个旋钮（后到那一路一进关停就把「写那行日志」这个动作延迟），
  断「**后到那一路返回时那行已经写出去了**」⇒ 修前**确定性 RED**（`Tests run: 13, Failures: 1`，
  新钉挂在 `:371`，而 `stop()` **0.023 s** 就返回）、修后 **GREEN**（`Tests run: 13, Failures: 0`，`11.29 s`）。
  ⚠ **另加一支真 JVM + 真 `SIGTERM` 探针**（`--spring.main.web-application-type=none`，不绑端口）：
  修前 `grep -c` = **0**（而 trace 里 `logSink.info CALLED` 明明发生了）、修后**连跑四次都是 1**
  （墙钟 `5.024370826 / 5.023942917 / 5.023176129 / 5.023098913 s`，修前是 `5.021678482 s` ⇒ **没翻倍**），
  stdout 那行是
  `INFO … [tor-qa-shutdown] com.graphbuilder.server.vectorqa : [vector-qa] 关停：已取消在跑/排队作业 1 个`，
  时间戳与 trace 的 `logSink.info RETURNED` **逐毫秒对上**（`01:08:38.494` ↔ `…,718,494`）。
- **反向验证：新增 5 处 + 重跑前批 7 处（另 1 处同面探针）⇒ 8 RED + 5 GREEN，其中 2 处登记为「变异面已消除」**：
  `H01` 后到那一路不 join（= V8f/V8g 的行为）**RED**（`:371`）/ `H02` `countDown` 挪到日志之前 **RED**（`:371`）/
  `H03` 换成一次性闸门 **RED**（`:393`）/ `H04` 去掉 join 上界 ⇒ **GREEN**（**1 条新 ⓒ**：`ROUND_JOIN_MILLIS`
  这个安全阀无观测点）/ `H05` `enterRound` 改成先 await 再换闩 ⇒ **GREEN**（**1 条新 ⓓ**，第 9 条）；
  重跑前批：`H06`(= V8f 的 `M01`，embed 侧认领)**RED**（`:275`）/ `G01` **RED**（`:211`）/
  `M03r` **5 红** / `M05r` **6 红** / `G02r` **6 红、整类 91.73 s** /
  ⚠ **`G03`（run 侧认领）与 `M02r`（不等认领、一律等活跃运行）由 RED 转 GREEN**
  （`H07` 是 `G03` 的同面探针、GREEN，**不重复计入** 1078）⇒ 登记 **2 处「变异面已消除」（5 → 7）**。
  判据：**join 把两轮完全串行化**——先到那一路不等到活跃子进程退出就不返回，子进程一退 waiter 就清
  `runActive`，而 `cancelTaskWork` 对活跃运行**不查是否已取消** ⇒ 第二轮**根本命中不了**；
  子进程也早已退出 ⇒ `await(exited)` 立刻返回，既不多等也不多杀。⚠ 结论**不是**「认领变死代码」，
  而是「**观测点被 join 吃掉**」：认领仍承重（join 超界、或子进程连 SIGKILL 都不理时可见），
  但钉它要花一轮 **10 s**、与 **11 s** 上界只差 **1 s** ⇒ 会引入间歇性（V8g 立的硬纪律不允许）
  ⇒ **刻意不加钉**。**累计 1071 → 1078 处**
  （**1023 RED + 38 ⓒ + 9 ⓓ + 7 处变异面已消除 + 1 处变异体自身编译不过**），
  「跑绿先怀疑夹具」累计 **159 → 164**；台账 **#288**，见 `docs/03-parity-testing.md` **§3.47**。
  `mvn -B -o test` **BUILD SUCCESS**：core **133** 类 / **1399** 例 + server **50** 类 / **610** 例
  = **183 类 / 2009 例**（`01:06`）；语料漂移门禁 → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**；
  `mvn -B -o -DskipTests package` → fat jar **46260917** 字节 / `BOOT-INF/lib` **49** 个
  （jar 内 `VectorQaMaintenance.class` = `2896e1a6…`、`VectorQaLogSink.class` = `abde087e…`，
  与 `target/classes` **逐一相同**）；⚠ **零语料改动** ⇒ 三份 golden 的 md5 **逐字未变**
  （**连续第八个**「一行 golden 都没动」的批次）。
- ⚠ **两条新纪律**：① 「**日志能不能落盘**」是**发生顺序**问题、不是**门面选择**问题——
  V8e 把出口换成 SLF4J 只保证「有人接」，**不**保证「接的那一刻它还活着」；
  ② **给重复副作用去重之前，先查它是否顺带承担着另一个隐性职责**（V8f 的「数到 0 就早退」
  既是「两行日志」的成因，**也是**「挡住 logging teardown」的机制）。
- ⚠ **收尾门禁又扫出一处「现值位置」的旧账面（台账 **#289**，⚠ 表头那一处是 **V8h** 漏改、例数链断在 V8f 是 **V8g** 起的漏改，都不是本轮新错）**：
  本页 `mvn -B test` 那张状态表的 **server 行**表头仍写「**78** 主类 / **50** 测试类 / **609** 用例」，
  而 V8h 实测是 **610**；同一格末尾那条 `NodeParityTest` 例数链停在「→ V8f 的 **608**」，
  **V8g 的 609 与 V8h 的 610 两级都没接上**。⚠ 与 **#278 / #280 / #283 / #285 / #287** 同族，
  但⚠ **门禁本身是命中了的**：`609` 正是本轮追加进「旧值清单」`grep` 的 V8g 现值之一，
  那条 grep **确实打到了这一行**，却因为「同一个数字在 `docs/05` §9 的 V8g 行里是历史句」而被**整条放过**
  ⇒ **纪律再补一条**：旧值清单命中后逐条判「现值还是历史」时，判据必须是**「这一格/这一行本身是不是当前结论」**，
  不能因为同一个数字在**别处**是历史句就放过。⚠ 扫描口径随之扩大：`mvn -B test` 状态表的**表头计数**与
  **末尾例数链**每批都要复算（这一行写的是「**609** 用例」，#278 立的 `grep -rn "个测试类\|共 [0-9]* 用例"` 扫不到它）。
- **仍要在宿主机验的**：**不需要新步骤**（这一面已在沙箱内用真 JVM + 真 `SIGTERM` **确定性**钉住）；
  重打包后照 **`V9-host-runbook.md` §5.1** 复验即可 ⇒ 那行 `grep -c` 应为 **1**
  （V8f 之前 **2**、V8f–V8g **0**）。⚠ 唯一要留意的是 `TimeoutStopSec`：`stop()` 现在会**阻塞**到
  本轮关停（含 join，上界 ≈ **11 s**）做完 ⇒ 建议 **60**；关停墙钟可能比 V8g 那版**多几秒**
  （串行化了「取消」与「关上下文」），但**不会翻倍**。

**明确不移植**

- ~~`routes/vector-qa.js` + `tools/vector-qa/*`~~ —— **已翻案，见上面的 Phase 4**（原判断：约 2600 行的独立功能域，保留 Node 微服务；实测是 **3079 行 / 19 个端点**）
- `web/`（React 前端）—— 由 nginx / 宿主平台提供
- `services/builder-agent/`（Python 服务）—— **不移植**；台账 **#297** 起对话建图整体移除，Java 侧连代理都不再提供
- `scripts/*`（运维脚本）—— 改由平台定时任务承接或保留 Node 脚本

## 与 Node 版的关系

迁移期两个版本**并行运行、共用数据目录**，由网关按路径分组分流。
关键约束：per-asset 锁只在进程内生效，所以**写路径必须整组切换**（需要停机窗口），
只读与计算类端点可以逐个灰度。分组、切换步骤与回滚触发条件见 `docs/00-migration-plan.md` §5。

| 组 | 路径 | 切换粒度 |
| --- | --- | --- |
| A. 资产写路径 | `/api/org-graph/assets/**`、`/save`、`/publish`、`/draft-restore` | 整组同时切，不可拆 |
| B. 只读 / 计算 | `/status`、`/load`、`/template(s)`、`/validate`、`/release-gate`、`/quality/**`、`/reviews`、`/review-session`、`/parse-document`、`/document-triage`、`/source-model/export`、`/deploy-targets`、`/deploy-preview`、`/resolve-entities`、`/fill-gaps`、`/generate` | 可逐端点切 |
| B2. 增强与审核写路径 | `/enhance/proposals`、`/enhance/proposals/task`、`/reviews/decide` | 不碰 manifest / 版本 / 草稿，可与 A 组分开切；但 `/enhance/proposals` 与其 `/task` **必须同切**（见下） |
| B3. 采纳与应用写路径 | `/reviews/apply` | **随 A 组一起切**（会写草稿与草稿源表，并归档旧稿） |
| B4. 部署编排 | `/deploy-graph`、`/deploy-progress` | **两者必须同切**（进度表在进程内存）；批次 2C-2c + 2C-2b-2b 已交付，整组可切（Neo4j 走 HTTP tx，隧道端口须为 7474，见下）。⚠ **上游同步轮起两侧必须同版本**：`incremental` 缺基线在 Node `2762ce2` 之后与 Java 一样是 **409**，而更早的 Node 会**静默转全量清图重写**——把 `/deploy-graph` 指到旧版 Node 就等于让用户选的「增量」变成「全量」 |
| C. 未移植 | ~~所有返回 501 的路径~~ **已空**：批次 3E-2 之后全工程无条件 501 归零，只剩 `server/service/DocumentParseService.java:102` 一处**条件性** 501（宿主排除 POI/PDFBox 时） | 无路径可切，**别拿这处条件性 501 做灰度回退** |
| D. 独立域 | `/api/vector-qa/**`、`/api/graph-builder/tools/**` | `/api/vector-qa/**` 保持指向 Node；`/api/graph-builder/tools/node-review` 批次 3E-1 起**可切**（⚠ 失败是裸 `{"error":"…"}`、无 `error.code`），其余 `/api/graph-builder/**` 仍归 Node |
| D2. Agent 前缀 | `/api/org-graph/builder-agent/**` | **台账 #297 起整体移除**：对话建图（`BuilderAgentChat`、AI 抽屉的补全/对话页签）不再交付，`proxyBuilderAgent` 也不移植；⚠ **`/auto-build` 页面本身保留**（已改为纯文件导入驱动，仍为默认落地页）。网关**不要再给这个前缀写 `location`**；若仍有旧客户端打过来，Java 侧落 `/**` 兜底 ⇒ **404** `ORG_GRAPH_ROUTE_NOT_FOUND`（台账 #212）。⚠ 原先归 Java 的 `audit-stream` 已迁到 **`POST /api/org-graph/audit-stream`**（仍须 `proxy_buffering off` + `client_max_body_size ≥ 64m`），网关只需按这一条精确路径分流 |

> **B2 组为什么不能拆开**：`async` 模式的提议任务表是**进程内存**（`EnhanceTaskRegistry`，TTL 30 分钟）。
> Node 签发的 `taskId` 在 Java 进程里查不到，反之亦然，跨实现轮询必然 404 `TASK_NOT_FOUND`。
> `/reviews/decide` 写的是 `quality/reviews/*.json`，两个实现的文件格式逐字节相同，
> 因此它可以与 B 组分开切。
>
> **三个文档端点（批次 2D-1 / 2D-2）落在 B 组**：`/parse-document`、`/document-triage`、
> `/source-model/export` 都是 POST 但**无写副作用**（只读 `data/`，产物只回给调用方，
> 不落盘、不改 manifest），按只读口径逐端点灰度即可。批次 2D-2 之后 `/parse-document`
> 的二进制通道也有默认实现了，**不再需要能力探测分流**，整条路径可以整体切。
> 两点注意：宿主若排除了 POI / PDFBox，对应扩展名会退回 501；pdf 通道 Java 返回 200 而
> Node **恒 500**（`pdf-parse` 2.x 的 API 漂移），别把它当回归。
>
> **B3 组是批次 2B-2 新增的**：`/reviews/apply` 会 `saveDraft(force:true)` 覆盖
> `drafts/org-graph-draft.json` 与 `drafts/source-model.json`，并把旧草稿归档到 `drafts/history/`
> ——写副作用与 `/save` 同级，所以它**从 C 组移出来、随 A 组同切**（停机窗口或全集群单副本）。
> 两个实现同时接受 apply 会丢更新，甚至互相归档对方的产物。
>
> **`/generate`（批次 3C-2）落在 B 组，但它是 B 组里唯一会出网调模型的**：
> 不写盘、不动草稿 / manifest / 版本，按只读口径逐端点灰度即可，但**必须与模型通道同批切**
> ——宿主没装配 `LlmClient`（或 `LLM_API_KEY` 为空）时端点回 **503**
> `ORG_GRAPH_LLM_UNAVAILABLE`，而 Node 侧同一台机器可能已经配好了 env，两边行为会不一致。
> ⚠ **网关不能按响应体的 `success` 判活**：这个端点用专有外壳
> `{success, document, validation}`（**不套** `{success,data}`），且 `success` 是**校验结论**
> ——产物不合法时仍返回 **200** 且 `success:false`。只能按 HTTP 状态码判活。
> 另：`/generate` **不在** Node 的 `LARGE_BODY_PATHS` 里 ⇒ 请求体上限 **1MB**
> （`BodyLimitFilter` 已镜像），长描述要在网关侧截断而不是放宽上限。

> **B4 组是批次 2C-1 新增的**：`/deploy-progress` 读的是 `DeployProgressRegistry`——
> **进程内存**里的进度表（Node 侧同样是模块级 `Map`，进程重启即失）。`POST /deploy-graph`
> 在哪个进程里跑，进度就只有那个进程知道，所以两者**必须同切**；只切 `/deploy-progress`
> 会让前端轮询恒得 `{status:"idle"}`，比 501 更难查（与 B2 组同一类约束）。
> 批次 2C-2c + 2C-2b-2b 已交付这两个端点，**整组可以切了**，HugeGraph 与 Neo4j
> 两条通道都能写。切 Neo4j（`targets:["remote"]`）之前请先确认
> **`NEO4J_SSH_FORWARD_PORT=7474`**——Java 侧走 HTTP tx 端点，`bolt://…:7687` 会被重写成
> `http://…:7474`，隧道若仍转发 7687 就连不上；届时 POST 仍 200 `started`，
> 失败只体现在进度表 `status:"failed"` 与审计 `results` 里，不体现在响应码上。
> `/deploy-targets` 与 `/deploy-preview` 不在此组：只读、无写副作用，按只读口径进 B 组即可。

## 已知限制

- **zh-CN 排序有 6.25% 的同档残差**：多音字主读、生僻字、纯标点数字串与全角 Latin 的细序与 ICU 不同，
  源于 JDK 的 CLDR 数据；跨档比较零分歧。见 `docs/03-parity-testing.md` §4.3.1。
- **pdf 通道与 Node 存在刻意偏离**：Node 侧 `pdf-parse` 已升到 2.x（导出对象而非函数）而路由仍按
  1.x 调用，任何 pdf 上传都恒 500 `ORG_GRAPH_ERROR`；Java 侧用 PDFBox 按设计意图返回 200。
  这是**已登记**的偏离（golden 记 Node 的 500，测试同时断言 Java 的 200 + 精确文本），
  做端到端 diff 时不要当成回归。见 `docs/03-parity-testing.md` §7 #69。
- **二进制解码依赖 POI / PDFBox**：两者是 `server` 模块 `<optional>true</optional>` 的编译依赖，
  独立进程的 fat jar 自带；宿主以 starter 方式 `@Import` 集成时**不会**被传递过去，
  需自行引入 `org.apache.poi:poi-ooxml:5.3.0` 与 `org.apache.pdfbox:pdfbox:3.0.3`，
  或注册同名 Bean（`xlsxTextExtractor` / `docxTextExtractor` / `pdfTextExtractor`）顶掉默认实现。
  两个库都缺席时对应的 `@ConditionalOnClass` 配置整体退避、服务照常启动，
  那几个扩展名返回 501。另注 parent pom 显式钉了 `commons-codec:1.17.0`
  （Spring Boot 的 BOM 会压到 1.16.1，而 POI 5.3.0 要 1.17.0）。见 `docs/04-integration-guide.md` §2 与 §4。
- **解码器有两处已知简化**：HSSF（`.xls`）**不建模** 1904 纪元（POI 没给 DATEMODE 公开访问器），
  1904 纪元老 `.xls` 里的日期会按 1900 纪元渲染（`.xlsx` 不受影响）；docx 的 `w:sym` 符号字符
  不转换（不移植 `dingbat-to-unicode` 整表），`w:sdt` 的 checkbox 分支与脚注/尾注/批注正文也不展开
  ——Node 侧的 mammoth 同样只出 warning。
- **xlsx 产物不逐字节相同**：`/source-model/export` 的字节流与 Node 的 SheetJS 产物注定不同
  （zip 条目顺序、压缩器、`docProps`），`Content-Length` 因此对不上。对拍口径是
  「读回 AOA 逐格相同 + 响应头逐项相同」，见 `docs/03-parity-testing.md` §3.8。
- **部署链路已整条落地，两条图后端通道对等**：批次 2C-2c 交付了 `POST /deploy-graph` 与
  `GET /deploy-preview`，批次 2C-2b-2b 补齐 Neo4j 写入主体，加上 2C-1 的两个只读端点，
  四个部署端点全部可用。**HugeGraph 通道**（隧道 → schema → 清洗 → 顶点 → 边 → 向量 →
  prune → 闭合校验）与 **Neo4j 通道**（隧道 → 清洗 → 索引 → 向量 → 向量索引 → 树 →
  场景元数据 → 闭合校验）都能端到端跑。任一目标失败时 POST 仍 200 `started`、
  失败落在进度表 `status:"failed"` 与审计 `results` 里，`deployedVersions`
  **只写 `status=='ok'` 的目标**——**不静默降级**。⚠ Neo4j 走 HTTP tx 端点，
  `NEO4J_SSH_FORWARD_PORT` **必须是 7474**。**Neo4j 通道已在真机冒烟过**（Neo4j 5.26.32
  community，HTTP tx；只读校验 + 一个即建即删的向量索引探针），冒烟当场揪出并修掉一个
  **静默 bug**：`Neo4jHttpDriver` 原先读响应壳的 `results[0].rows`，而 Neo4j 的 HTTP
  transactional API 用的是 **`data`** ⇒ 每条查询都返回 0 行、写入却照发，于是 `CREATE INDEX`
  明明成功（索引已 ONLINE）也读不回状态，部署恒卡在 `indexing`（前端「创建 id 索引」报
  「索引 X 不存在」）；同一 bug 还会让预清理判定「删了 0 个」、基线回读恒空、闭合校验计数全 0。
  详见台账 #220 与 `docs/03-parity-testing.md` §7.23。**HugeGraph 通道仍未在真实图库上跑过**
  （验证环境禁一切 socket），首次联网部署需人工验收。要换掉内建实现，注入 `GraphBackends`
  Bean 后 `registerBackend("neo4j", 自己的实现)` 即可遮蔽内建工厂。
- **`core` 的部署组件已全部接上 Spring 装配**：批次 2C-2c 之后 `GraphBackends` / `VectorStores` /
  `EmbeddingService` / `GraphDeployer` / `DeployTargets` 都是 `@Bean @ConditionalOnMissingBean`，
  `deploy.*` 配置**真的被写路径读**（此前只被 `/deploy-targets` 拿去做可用性判定）。
  `EmbeddingService` 的 `shutdown()` 挂在 `destroyMethod` 上——宿主若覆盖这个 Bean，
  请自己保证它仍被触发，否则最后一批 embedding 磁盘缓存会丢。
  `HugeGraphClient` / `HugeGraphSchema` / 两个后端实现仍**刻意不是 Bean**（每次 `resolveBackend`
  新建实例，跨部署复用会让进度回调漏到下一次）。
- **向量缓存吃常驻堆，小内存机器必须配条数上限**：`data/embeddings-cache.json` 是从内存缓存整体
  写出的，条数上限默认 **20000**，而 1024 维向量在 Java 侧是装箱 `DoubleNode`（单条常驻约 29KB，
  Node 的紧凑 double 数组约 8KB）⇒ 满载约 **580MB**，JVM 默认最大堆却只有物理内存的 1/4
  （4GB 机器约 930MB）。本机实测就是这样在部署收尾的 `flushDiskCache` 上
  `OutOfMemoryError: Java heap space`。已修两处：落盘改成**逐条流式写** + `.tmp` 后 `move`
  （字节与 `Json.stringify` 完全相同，不再有几百万字符的中间 String），
  `EMBEDDING_CACHE_MAX_ENTRIES` 也补进了 `application.yml` 的直传表（此前**传不进**
  `EmbeddingService`，只能恒用默认值）。⚠ 常驻堆本身没降，小内存机器仍要显式配
  `EMBEDDING_CACHE_MAX_ENTRIES=3000~5000` 并给堆（`JAVA_OPTS="-Xmx2g" scripts/dev-up.sh`）；
  经验公式「条数 × 29KB × 1.4 < -Xmx」。见 `docs/04-integration-guide.md` §7 与
  `docs/03-parity-testing.md` §7.26 #229。
- **`FETCH_UNAVAILABLE` 的文案保留 Node 原文**：`当前 Node 运行时不支持 fetch`——Java 侧触发条件
  是「没给 `HttpTransport`」，与 fetch 无关，但这条 message 会原样透到前端，改写就对不上 golden
  （台账 #108）。
- **SSH 隧道已落地，但传输层无法在沙箱里对拍**：三份 `tools/*-ssh-tunnel.js` 合成
  `server/service/SshTunnels`（状态机）+ `MinaSshTunnelTransport`（Apache MINA SSHD，不用 JSch），
  已在 `graph-builder-server/pom.xml` 以 `<optional>true</optional>` 声明。验证环境**禁一切 socket**，
  所以对拍只覆盖到 `SshTunnelTransport` 这层接缝（脚本化实现，50 组输入），
  **真实 SSH 握手与端口转发没有跑过**——首次在能联网的环境里部署时，请把「只配 `*_SSH_HOST`
  的目标」当成需要人工验收的一项。`available:true` 仍只表示「配置就绪」，
  建连失败按 Node 语义报 502 `ORG_GRAPH_DEPLOY_*_TUNNEL_FAILED`（**不静默降级**）。
  宿主若有自己的网络出口（VPC peering / 堡垒机 / K8s port-forward），注册同名 Bean
  `sshTunnelTransport` 即可整体替换，不必引入 `sshd-core`。
- **上游同步轮带来的四处行为变化**（Node 侧 4 个 commit，详见 `docs/03-parity-testing.md` §7.25）：
  ① **`incremental` 缺基线现在是 409** `ORG_GRAPH_DEPLOY_BASELINE_UNAVAILABLE`，
  **不再静默降级为全量清图重写**；混跑期若 `/deploy-graph` 指向**旧版 Node**（`2762ce2` 之前），
  同一个请求在 Node 侧会静默全量 ⇒ B4 组务必两侧同版本。
  ② **响应头新增 `X-Request-Id`**（前端每次请求都带、后端原样回显），网关改写响应头时别剥掉。
  ③ **素材从三类收成两类**（`recall_term_set` 不再向量化）⇒ 同一份文档的 SceneText 条数下降，
  增量部署会据此**删掉**旧的 `recall_term_set` 顶点，这是预期行为、不是丢数据。
  ④ **日志出口换了一套**：业务行由 `core/logging/AppLog` 直出 `System.out/err`，
  `logging.level.*` 管不到它（级别走 `LOG_LEVEL` / `graph-builder.log-level`）。
- **上游同步轮 2 带来的三处行为变化**（Node 侧 3 个 commit，详见 `docs/03-parity-testing.md` §7.27）：
  ① **闭合校验默认从 `warn` 切成 `fail`**——`CLOSURE_CONTENT_STRICT` / `CLOSURE_STRICT_LEAF`
  什么都没配时，内容漂移（标题 / Scene 字段 / SceneText 文本 / 端点身份）与 `FunctionLeaf`
  的**多写**都会**阻断部署**（此前只告警）。存量库首次部署失败时先看报错文案里的偏差类别，
  确属历史残留再决定「跑一次全量对齐」还是「临时配 `warn`」；**别配 `skip`**（连采集都不做）。
  ② **`GET /deploy-preview` 的响应多一个 `targets[id].content` 键**（在 `hints` 之后）：
  只加键、不改既有键，但**逐字节比对响应体的客户端**（网关录制回放、契约测试）需要同步。
  ③ **增量刷新会真的删东西了**：关系边整表重建、已下线属性清理、孤儿按**期望 ROOT id** 判定
  （自带 `node_type=ROOT` 的游离顶点不再被豁免）⇒ 第一次增量部署后库里的残留会明显减少，
  这是预期行为。
- **上游同步轮 3 带来的两处行为变化**（Node 侧 3 个 commit，详见 `docs/03-parity-testing.md` §7.28）：
  ① **`HUGEGRAPH_CLEAN_BATCH` 的代码默认值从 1000 降到 100**——什么都没配的宿主，
  整库清理的单批顶点数**静默变了**（这是上游的本意：服务端 `evaluationTimeout=30s` 是硬上限，
  实测 33k 顶点库 100≈0.3s / 300≈29.5s / 500 直接超时并**整批回滚**，用户看到的现象是
  「清理好像没生效」）。⚠ **别调大**；显式配过该键的环境不受影响。
  ② **清理轮次上限从静态 50 变成 `ceil(initial / batch) + 20`**：大库不再因为「轮次不够」
  误报 `HG_DROP_INCOMPLETE`（33k 顶点按 100 一批要 330 轮）；代价是**真的删不动**时要多跑
  20 轮才报错，失败会比以前**晚一点**才浮出来。显式传 `maxRounds` 的调用方口径不变。
- **上游同步轮 4 带来的五处行为变化**（Node 侧 3 个 commit，详见 `docs/03-parity-testing.md` §7.29）：
  ① **增量部署的基线边数口径收窄成「只数业务关系」**（层级边 + `same_as` + `confusable_with`）——
  此前 `HAS_SCENE` 锚定边也被算进去，**只要图里有场景就必然多于清单**，增量每轮都被判
  `baseline_count_mismatch:edges` 而**永久降级成全量**。修好之后第一次增量部署会明显变快，
  这是预期行为、不是「少删了东西」。
  ② **闭合校验从「比数量」扩成五类**（内容摘要 / ID 集合 / 向量标量 / 向量新鲜度 / 多余属性），
  五类**各自独立灰度**（`CLOSURE_HASH_MODE` / `CLOSURE_ID_SET_MODE` / `CLOSURE_VECTOR_SCALARS` /
  `CLOSURE_VECTOR_FRESHNESS` / `CLOSURE_PROPS_MODE`，缺省 `warn`）⇒ 存量库首次部署会看到一批
  新的中文告警（前缀 `[哈希] ` / `[ID集合] ` / `[向量库] ` / `[向量新鲜度] ` / `[多余属性] `）。
  ⚠ **先按 `warn` 跑一轮看告警**，确认是历史残留再决定「跑一次全量对齐」还是「切成 `fail`」；
  **别配 `skip`**（连采集都不做，等于把这一类校验彻底关掉）。
  ③ **部署会在图库里多写一个 `DeployMeta` 顶点**（L2 清单，存模型指纹与上一轮应有数量），
  另在 `data/deploy-manifests.json` 写一份 L1 兜底 ⇒ **`data/` 目录必须可写**，且这个新文件
  已进 `.gitignore`。⚠ L2 读不到时会保守地**全量重写向量**（宁可多写、不可少写），
  所以「换了图库连接串 / 清了库」之后第一次增量会慢，属预期。
  ④ **hugegraph 的部署进度多一个 `reconcile` 阶段**（`… vectors, prune, reconcile, closure`，
  前端标签「校准向量库标量」）⇒ **逐字节比对进度事件序列的客户端**（录制回放、契约测试）需要同步。
  ⑤ **`GET /deploy-preview` 的响应多一个 `targets[id].manifest` 键**（在 `hints` 之后、`content` 之前），
  `diff.summary.vectors` 多 `textChanged` / `metaChanged` / `pending` 三个计数，`hints` 的向量行
  改成「新增 X · 改文案 Y · 改元数据 Z · 删除 W」⇒ 只加键、不改既有键的语义，
  但**逐字节比对响应体的客户端**同样需要同步。
- **SSH 隧道的存活校验比 Node 覆盖更广（登记的刻意偏离）**：上游 `2762ce2` 只给
  `neo4j-ssh-tunnel.js` 加了 `tunnel.server.listening` 校验，另两份仍是 `if (tunnel) return url`；
  Java 三通道共用一份 `SshTunnels` ⇒ hugegraph / milvus **也一起校验**（同一个失效模式在它们身上
  照样成立，只是那次故障从 Neo4j 报上来）。golden 的 `singleton` 段因此有一处偏离，由
  `SshTunnelsTest.withLivenessRebuild` **变换 golden** 钉住——Node 哪天补上，golden 变成三轮、
  变换会多插一轮 ⇒ 断言变红提示删掉该方法。⚠ 另有两处**刻意不搬**：Node 在 `listen()` 成功之后
  那道 `if (lost)` 窄竞态兜底（SPI 只有 `isListening()` 一个存活探针，复用它会与「单例复用前先验
  存活」的语义打架；自愈点由 `GraphDeployer` 的 `refreshTargetUri` 每目标重新 `ensure` 承接），
  以及 `server.js` 的三个**进程级**兜底（`server.on('error')` / `unhandledRejection` /
  `uncaughtException`——Spring Boot 与容器 restart 策略各自承接；**请求内**的同步异常兜底有对应物）。
- **前端日志未做浏览器实跑验证**：`web/src/utils/logger.ts`、`main.tsx` 的全局兜底与两个 api 模块
  是逐字取自 Node HEAD（`diff -rq` 实测两侧 `web/src` 完全一致），但验证环境禁 socket ⇒
  没起过 dev server；只有 `npm run build:web` 的 `tsc` 过了一遍类型。
- **Neo4j 传输层已改写**（批次 2C-2b-2b）：Node 用真 Bolt driver，Java 按既定选型不引 driver、
  改走 HTTP tx 端点（自动提交 `POST /db/{db}/tx/commit`；显式事务 `POST /db/{db}/tx` 取
  `commit` URI → `POST …/tx/{id}` → `…/commit` 或 `DELETE …/tx/{id}` 回滚）。接缝是
  `core/backend/Neo4jDriver` SPI，宿主可注入自己的 `Neo4jDriver.Factory`
  （`Neo4jBackend` 六参构造器）换回 Bolt。Cypher 语句**逐字相同**（公开那批已在 2C-2b-2a
  逐字节对拍），对拍口径定在「有序 `(cypher, params)` 序列 + summary / closure 结果」——
  golden 的 I-2 段 **42 例 0 diff**，另有 `Neo4jHttpDriverTest` **21 例**非 golden 自检钉住
  地址重写 / 事务映射 / 参数类型 / 错误映射；**传输错误码与重试语义两侧不逐字对齐**。
  ⚠ `bolt://` / `neo4j://`（含 `+s` / `+ssc`）会被重写成 `http(s)://…:7474`，
  所以 SSH 隧道转发端口必须是 7474 而不是 7687。
- **部署进度表在进程内存**：`DeployProgressRegistry` 不落盘、不进 Redis（Node 侧同样是模块级
  `Map`，进程重启即失）。多副本部署时必须由网关按 `deployId` 粘性路由，否则轮询会随机拿到
  `idle`；灰度时 `/deploy-graph` 与 `/deploy-progress` 必须同切（`docs/00-migration-plan.md` §5.1 的 B4 组）。
- **非数字的端口 / 批量配置会让 Java 起不来**：Node 是 `Number('abc') || 默认`，静默回落；
  Java 的 `int` 绑定在 **Spring 启动阶段**就失败。可观察的回落结果一致，暴露时机不同
  （`docs/03-parity-testing.md` §7 #92）。
- **`/fill-gaps` 未配模型时是 503 而不是 501**（批次 3B-1）：`ORG_GRAPH_LLM_UNAVAILABLE`
  不属于「未移植」那一类，所以「网关对 501 做一次 `proxy_next_upstream` 回退 Node」的兜底
  对它**不生效**——切了这条路径又没配模型，前端拿到的是 503 而不是回退到 Node。要么保证
  Java 侧的 `LlmClient` 有路由（`graph-builder.llm.apiKey` 非空，或按 `docs/04-integration-guide.md` §4
  注册同类型 Bean 接管），要么先别切 `/fill-gaps`。`/resolve-entities` **零模型调用**，无此顾虑。
  另注 `GraphToolsService` 构造注入 `LlmClient`，而后者是 `@Bean @ConditionalOnMissingBean`：
  宿主若把这个 Bean 整体**排掉**（而不是覆盖），这两个端点会因 `UnsatisfiedDependencyException`
  **启动失败**——要「不接模型」请注入一个 `route()` 返回 `null` 的实现。
  与 `/document-triage` 的 `relevance` fail-open 是**刻意相反**的取舍：填充是写路径，
  静默降级会让用户以为补全成功了。
- **`audit-stream` 是 SSE 帧流，状态码恒 200**（批次 3E-2；台账 **#297** 起路径为
  `POST /api/org-graph/audit-stream`，不再是 `builder-agent` 前缀）
  返回 `text/event-stream; charset=utf-8`（⚠ **分号后带空格**，同 #207 的口径）+ `cache-control: no-cache`
  + `connection: keep-alive`，每帧 `data: <json>` + 空行。响应头在校验之前就发出去了 ⇒
  **无论成败都是 200**，失败只靠 `{type:"error"}` / `{type:"warning"}` 事件表达，
  **前端只能拿最后一帧 `done` 当「正常结束」的唯一判据**（资产不存在 / 模板损坏是
  **200 + 零帧空 body**，不是 404）。请求体上限 **64MB** 且**超限不返 413**——整条路径
  **不受 `BodyLimitFilter` 管辖**，`AuditStreamController.readBody` 把超限 / IOException / 空体 /
  解析失败一律折成空对象（复刻 Node 的 `parseBody(...).catch(()=>({}))`）。
  ⚠ 网关侧必须 `proxy_buffering off`（否则帧被攒到最后一次性吐出，流式毫无意义）
  且 `client_max_body_size ≥ 64m`（网关自己先 413 就轮不到 Java 折空对象了）。
  `AuditStreamService` 构造注入 `LlmClient`（整体排掉 Bean 会**启动失败**），
  且是 **fail-open**：没配模型时推一帧 `warning: LLM 不可用：未配置 LLM API Key`
  后照常 `merged` + `done`，**不是 503**
- **无跨进程文件锁**：多副本部署会丢更新，先单副本，或在 `AssetStore` 覆盖实现里换
  `FileChannel.lock()` / 分布式锁（Phase 2 收尾时仍未落地）。
- **认证由宿主接管**：Node 版本身不做认证（依赖内网边界），本工程也不引入认证逻辑。
- **`jdk.localedata` 依赖**：中文模板名列表按拼音排序需要 CLDR 数据；
  若宿主用 `--limit-modules` 排除了该模块，档内拼音序会退化（脚本档位重排仍生效，功能不受影响），
  见 `docs/03-parity-testing.md` §4.3。
- **Jackson 下限 2.16**：`Json.PRETTY` 依赖 `Separators.Spacing`（对齐 `JSON.stringify` 的 `": "`）
  与 `withObjectEmptySeparator` / `withArrayEmptySeparator`（对齐空容器 `{}` / `[]`）；
  parent `pom.xml` 里 `jackson-bom` 必须排在 `spring-boot-dependencies` 之前，改版本时不要动这个顺序。

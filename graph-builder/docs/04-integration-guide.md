# 宿主 Java 平台集成手册

> 面向「把 graph-builder 并进已有 Java 平台」的落地手册：依赖、装配、Bean 覆盖点、
> 配置对照、与 Node 版并存的注意事项、冒烟清单。
> 契约与端点覆盖情况见 `02-api-contract.md`，验证方式见 `03-parity-testing.md`。

## 1. 三种集成形态

| 形态 | 依赖 | 适用 | 代价 |
| --- | --- | --- | --- |
| A. 独立进程 | 无（直接跑 jar） | 迁移期与 Node 版并行、灰度分流 | 多一个部署单元，需要网关按路径分流 |
| B. 作为 Web 模块并入 | `graph-builder-server` | 平台本身就是 Spring Boot，想少一个进程 | 需处理 Jackson / 异常处理 / 路径前缀的冲突（§5） |
| C. 只嵌入领域能力 | `graph-builder-core` | 只想在自己的发布流程里插一道「模板校验 + 质量门禁」 | 无 HTTP，需自己接存储 |

三者可组合：先 A 跑通并灰度，稳定后按 B 并入；C 任何时候都能单独用（`core` 零 Spring 依赖）。

### 1.1 形态 A：独立进程

```bash
cd graph-builder-java
mvn -q -DskipTests package
DATA_DIR=/srv/graph-builder/data PORT=3000 \
  java -jar graph-builder-server/target/graph-builder-server-1.0.0.jar
```

`spring-boot-maven-plugin` 的 `repackage` 已在 `graph-builder-server/pom.xml` 里配好，
产物是可执行 fat jar，主类 `com.graphbuilder.server.GraphBuilderApplication`。

### 1.2 形态 B：`@Import` 并入平台

```java
@SpringBootApplication
@Import(GraphBuilderServerConfiguration.class)
public class PlatformApplication {
    public static void main(String[] args) {
        SpringApplication.run(PlatformApplication.class, args);
    }
}
```

`GraphBuilderServerConfiguration` 做三件事，都不会干扰宿主：

- `@ComponentScan(basePackages = "com.graphbuilder.server")` —— **只扫自己的包**，不动宿主的扫描路径；
- `@EnableConfigurationProperties(GraphBuilderProperties.class)` —— 绑定 `graph-builder.*`；
- **28** 个 `@Bean`，全部带 `@ConditionalOnMissingBean`（§4）；其中 8 个是批次 2C-2c 接上的部署链路，
  `ExtractEngineFactory`（`/extract` 的抽取引擎接缝）是批次 **3D-3** 加的，
  **最后 8 个是 Phase 4（vector-qa）加的**（`vectorQaWorkerLauncher` → `vectorQaMaintenance`）。
  ⚠ 这 28 个只是 `GraphBuilderServerConfiguration` 自己的；另有 **4 个条件装配类**各自贡献
  Bean——`PoiDocumentExtractorConfiguration`（2 个：xlsx / docx）、
  `PdfBoxDocumentExtractorConfiguration`（1 个：pdf）、`SshTunnelConfiguration`（1 个：SSH 隧道），
  以及批次 **V2b** 新增的 `WorkbookReaderConfiguration`（1 个：`workbookReader`）
  ⇒ **§4 的表由 18 行涨到 27 行**（新增 `workbookReader` 与 8 个 vector-qa Bean）。这几个类都用 `@ConditionalOnClass` 退避，
  宿主排掉对应 optional 依赖时**整个配置类不生效**，不会因缺类而启动失败。

配置写进宿主的 `application.yml` 即可，不必引入本工程的 `application.yml`
（它里面的 `server.*` / `spring.*` 是独立部署时的取值，并入时应由宿主决定）。

### 1.3 形态 C：只依赖 `core`

```xml
<dependency>
  <groupId>com.graphbuilder</groupId>
  <artifactId>graph-builder-core</artifactId>
  <version>1.0.0</version>
</dependency>
```

`core` 只依赖 `jackson-databind` 与 `slf4j-api`，无 Spring、无 IO、无外部客户端，
所有入口都是静态方法，可以直接嵌进平台自己的服务：

```java
// ① 模板驱动的图校验（发布前拦一道）
ValidationReport report = X6GraphTemplateValidator.validateGraph(template, document);
if (!report.valid()) {
    throw new GraphBuilderException(ErrorCodes.VALIDATION_FAILED, "图谱校验未通过", 400)
            .withValidation(Json.mapper().valueToTree(report));
}

// ② 质量扫描 + 评分（确定性部分：结构层 G01/G02 + 连通性）
QualityScan.Result scan = QualityScan.scan(
        QualityScan.Options.of(sourceModel, document, template));

// ③ 增量部署的预演（纯计算，不碰数据库，可安全暴露给前端）
ObjectNode diff = GraphDeployDiff.diffDocuments(baseline, target, GraphDeployDiff.Options.none());
List<String> impact = GraphDeployDiff.describeImpact(diff.path("summary"));

// ④ 内容摘要（判定「内容是否真的变了」）
String digest = GraphDigests.documentDigest(document);

// ⑤ 表格 → 源模型 / 路径表 → 图文档（批次 3D-1b，纯函数、零 I/O、零 SPI）
//    四个入口都只收一个 options 对象（与 Node 逐字同形），列映射另有一个独立导出
ObjectNode columnMap = SourceModel.normalizeColumnMap(columnsNode); // ⚠ 只有 1 个参数
ObjectNode model     = SourceModel.fromRows(options);      // ID 直连通道：{rows, headers, columns, …}
ObjectNode report    = SourceModel.validate(model);        // 落盘前先过一道：{valid, errors, warnings}
ObjectNode pathModel = SourceModel.fromPathRows(options);  // 路径前缀降级通道
ObjectNode document  = IdTreeMapper.buildDocumentFromPathTree(options); // {rows, columns, template, fileName}
```

> `core` 不含存储。要读写资产文件，需要 `server` 模块的 `AssetStore` / `AssetRegistryStore`，
> 或者宿主自己实现持久化——`core` 的所有方法都只接受 `JsonNode`，不关心数据从哪来。
>
> **批次 2C-2b-1 起 `core/text/UriEncoding` 也在 `core` 里**（原先在 `server/web`）：它是
> JS `encodeURIComponent` / `decodeURIComponent` 的逐字等价物，`HugeGraphClient` 拼 REST 路径
> 要用（`basePath` / `deleteSchema` / `getTask` 都得编码 label 与 task id），而 `core` 不能反向
> 依赖 `server`。宿主若在别处也有同名工具，注意口径差异：JS 不编码 `!'()*-._~` 与字母数字，
> 但**会**编码空格为 `%20`（不是 `+`），与 `java.net.URLEncoder` 不同。

## 2. 依赖与版本

| 依赖 | 版本 | 说明 |
| --- | --- | --- |
| JDK | 17 | `maven.compiler.release=17`，用到 record / switch 模式匹配 |
| Spring Boot | 3.3.5 | 仅 `server` 模块需要；3.2+ 应可直接引入 |
| Jackson | 2.17.2 | **下限 2.16**：`Json.PRETTY` 依赖 `Separators.Spacing` 才能对齐 `JSON.stringify` 的 `": "` |
| slf4j | 2.0.16 | 仅 `core` 的日志门面 |
| JUnit 5 / AssertJ | 5.10.3 / 3.26.3 | 测试域 |
| Apache POI | 5.3.0 | **仅 `server`，`<optional>true</optional>`**：`/parse-document` 的 xlsx / xls / docx 解码。连带 `poi` / `poi-ooxml-lite` / `xmlbeans` / `commons-compress` / `commons-io` / `log4j-api`。fat jar 自带，宿主以 starter 方式集成时**不继承**（见 §4） |
| Apache PDFBox | 3.0.3 | 同上，pdf 解码；连带 `fontbox` / `pdfbox-io` |
| Apache MINA SSHD | 2.13.2 | **仅 `server`，`<optional>true</optional>`**：批次 2C-2c 的 SSH 隧道默认实现（`sshd-core`，连带 `sshd-common` + `mina-core`）。**exclude 掉 `org.slf4j:jcl-over-slf4j`**——sshd 的父 POM 把它钉在 1.7.32，与 Spring Boot 3 管理的 2.0.16 冲突，而 Spring 侧本来就用 `spring-jcl` 桥接。缺席时 `SshTunnelConfiguration` 整体退避（§4） |
| commons-codec | **1.17.0（显式钉版）** | `spring-boot-dependencies` 会把它压到 1.16.1，而 POI 5.3.0 要 1.17.0。parent pom 直接声明的 `dependencyManagement` 条目优先于 import 进来的 BOM，所以这一条同时解决版本冲突与「宿主仓库里只有 1.17.0」（离线环境否则直接构建失败，见 `03-parity-testing.md` §7 #89）。**宿主若统一管 codec 版本，请确认 ≥ 1.17.0** |

parent `pom.xml` 里 `jackson-bom` **刻意排在 `spring-boot-dependencies` 之前**：
Maven 的 import BOM 是「先声明者胜」，若顺序反了 Jackson 会被 Spring Boot 降到 2.15，
`Separators.Spacing` 不存在 → 编译失败。改版本时不要动这个顺序。
`commons-codec` 那条钉版同理，是「直接声明的条目优先于 import 的 BOM」这条规则的第二次应用。

未引入的依赖（避免与宿主冲突）：

- **不引** `neo4j-java-driver` / `hugegraph-client` —— 图后端走 `java.net.http.HttpClient` 直连 REST。
  批次 2C 的选型已确认沿用这条，**批次 2C-2b-2b 已按此实现完毕**：Neo4j 从 Bolt 改走
  HTTP tx 端点（自动提交 `POST /db/{db}/tx/commit`；显式事务 `POST /db/{db}/tx` →
  `POST …/tx/{id}` → `POST …/tx/{id}/commit` / `DELETE …/tx/{id}`），
  HugeGraph 走 Gremlin HTTP，Cypher / Gremlin 语句与 Node **逐字相同**，只有传输层不同。
  接缝抽在 `core/backend/Neo4jDriver`（SPI）上，默认实现是 `Neo4jHttpDriver`；
  宿主有 Bolt 连接池就注入自己的 `Neo4jDriver.Factory`（§4）。
  ⚠ **连带影响运维口径**：`Neo4jHttpDriver` 会把 `bolt://host:7687` 重写成
  `http://host:7474`，所以 `NEO4J_SSH_FORWARD_PORT` 要配 **7474**（§7 有醒目告警）；
- `org.apache.sshd:sshd-core` + `sshd-common` **2.13.2**（连带 `mina-core`）——
  **自批次 2C-2c 已在 `graph-builder-server/pom.xml` 以 `<optional>true</optional>` 声明**，
  是 SSH 隧道 SPI 的默认实现，替代 Node 的 `ssh2`；不用 JSch（授权与 API 稳定性）。
  按 `00-migration-plan.md` §2.2 的 SPI 纪律隔离在 `server`、做成条件装配
  （`@ConditionalOnClass(SshClient.class)`），宿主可以用平台自己的网络出口方案整体替换
  （Bean 名 `sshTunnelTransport`，§4）。`optional` 的含义与 POI / PDFBox 一致：
  独立进程的 fat jar 自带，以 starter 方式 `@Import` 时**不传递**，宿主需自行引入或注册同名 Bean；
  两者都缺时服务照常启动，只配了 `*_SSH_HOST` 而没有直连 URL 的目标在部署时报 502（§6.3）。
  **这是 Phase 2 唯一新增依赖的一批**；
- POI / PDFBox **只进 `server`，且是 `<optional>true</optional>`** —— 批次 2D-2 起
  `/parse-document` 的 docx / pdf / xlsx 通道有默认实现，但两个库仍按 `00-migration-plan.md` §2.2 的 SPI 纪律
  隔离在 `server`，**`core` 一律不感知**（`core` 里与解码有关的只有 `SheetJsFormat` 与
  `JsNumbers`，那是纯计算，零第三方依赖）。`optional` 的含义对宿主很实际：
  打独立进程的 fat jar 时两个库都在、开箱即 200；以 starter 方式 `@Import` 进平台时
  **不会**被传递过去，宿主需自行引入这两个构件，或注册同名 Bean 顶掉默认实现（§4）。
  两个库都缺席时对应的 `@Configuration` 整体退避（`@ConditionalOnClass`），
  服务照常启动，只是那几个扩展名返回 501。文档**导出**侧从来不需要它们：
  `XlsxWriter` 自带零依赖的 `SimpleXlsxWriter`（纯 JDK `java.util.zip` + 手写 OOXML）；
- **不引** 任何 ORM / 连接池 —— 状态是文件，不是数据库。

## 3. 构建与测试

```bash
cd graph-builder-java
mvn -q -DskipTests package          # 编译 + 打 fat jar（要 repackage 的那套构件，见下方注）
mvn -q -DskipTests -DskipBootJar package   # 离线机上的出口 / 只要普通 jar 时的更快出口（宿主以 starter 方式集成），压根不解析 repackage
mvn -B test                         # 全量单测（core 129 个测试类 + server 56 个测试类，共 1838 用例）
mvn -pl graph-builder-core test     # 只跑领域内核（无 Spring，最快）
mvn -pl graph-builder-server -am test -Dtest=NodeParityTest \
    -Dgraphbuilder.parity.dataDir=/path/to/graph-builder/data   # 双跑对拍
#   ⚠ **只跑 server 模块必须带 `-am`**（顺带把 core 一起构建）：core 没 `mvn install` 进本地
#     仓库时，`mvn -pl graph-builder-server test` 会因解析不到
#     `com.graphbuilder:graph-builder-core:1.0.0` 直接失败，报错看起来像依赖缺件而不是模块没构建
#   ⚠ **定向跑多个测试类用逗号**：`-Dtest=A,B`。写成 `-Dtest=A+B` 会**匹配不到任何类**，
#     再配上 `-Dsurefire.failIfNoSpecifiedTests=false` 就成了「零测试也 BUILD SUCCESS」的**假绿**。
#     跑变异 / 反向验证时判定不能只看退出码：必须解析 `target/surefire-reports/*.xml`，
#     实证「预期的测试类确实出现且 `tests > 0`」，否则记 INVALID（既不算红也不算绿）
bash parity/verify-goldens.sh       # 语料漂移门禁：重跑全部生成器，逐字节比对已提交的 golden
#   ⚠ 本仓已把 parity/ 整体删除（台账 #219）⇒ 这一条在本仓跑不出来，golden 是**冻结语料**；
#     下面的条数与「一致 23 · 漂移 0 · 跳过 4」都是**迁移工作区**的实测值，只作历史记录读
#   27 条命令里 23 条参与校验（3 条只写 /tmp、1 条读真实 data/ 属环境相关，都自动跳过）；
#   跑完自动还原工作树。全量约 80 秒，CI 里建议用 --only= / --exclude= 分片
```

> **验证状态**：JDK 17.0.20.1 / Maven 3.8.7，`mvn -B test` **BUILD SUCCESS**，
> L1+L2 共 **2009 个用例全绿**（**183 个测试类**：core **133** 类 / **1399** + server **50** 类 / **610**）
> ——⚠ 这一行、以及下面逐批次的类数 / 例数 / `@Bean` 数 / Bean 覆盖点数，口径都是**迁移工作区**的
> （那边没有前端同源托管与内置模板库，却还带着后来被删掉的离线信封测试类）。
> **本仓（含 `web/` 同源托管、`BuiltinTemplateLibrary`、`RequestLogFilter`，不含离线信封）合入
> Phase 4 之后的实测值是 `mvn -B -o clean test` = 188 类 / 2010 例**
> （core **131** 类 / **1353** + server **57** 类 / **657**，**BUILD SUCCESS**、0 失败）；
> ⚠ **上游同步轮 4（`e6a6ce5` / `f07499e` / `e8b640e`，见 `03-parity-testing.md` §7.29）之后为
> `mvn -B -o test -pl graph-builder-core,graph-builder-server` = 189 类 / 2031 例**
> （core **134** 主类 / **132** 测试类 / **1374** + server **83** / **57** / **657**，
> 连续三轮 **BUILD SUCCESS**、0 失败，2026-11-16 实测）。
> ⚠ **台账 #297/#298 之后为 185 类 / 1838 例**（core **132** 主类 / **129** 测试类 / **1358**
> + server **83** / **56** / **480**，2026-11-16 实测；Windows 上 44 例路径分隔符失败，Linux/macOS 全绿）。
> ⚠ 批次 **V4** 与 **V5** 那两次「1738」是**同数不同构**：V4 那 1738 = core 1374 + server **364**（含
> `NodeParityTest` 在真实 `data/` 上的 6 组对拍），V5 那 1738 = core **1380**（+`VectorQaEmbedTest`
> 的 6 例）+ server **358**；**V6 起 server 是 358 → 366**（+`VectorQaWorkerLauncherTest` 的 8 例），
> core 是 1380 → **1390**（+`VectorQaWorkerTest` 的 10 例）。
> **V7 起 server 是 366 → 563**（+`VectorQaRoutesEndpointTest` 的 **186** 例
> + `VectorQaControllerTest` 的 **7** 例，并把 `VectorQaWorkerLauncherTest` 8 → **10**、
> `ServerConfigurationWiringTest` 3 → **5**）、core 是 1390 → **1398**
> （+`VectorQaDetailRowsTest` 的 **8** 例）⇒ **178 类 / 1961 例**；
> **V8 是纯验证批**（零新增测试类、零语料改动），只补 **7 条 Java-only 断言**
> ⇒ **1961 → 1968**（`VectorQaRoutesEndpointTest` 186 → **188**、`VectorQaControllerTest`
> 7 → **8**、`ServerConfigurationWiringTest` 5 → **8**、`VectorQaDetailRowsTest` 8 → **9**）；
> **V8b（父进程关停面）净增 1 个测试类 / 9 例** ⇒ **1968 → 1977**、**178 → 179 类**
> （server **45 → 46** 类、**569 → 578** 例）：新增 `VectorQaMaintenanceTest`（**9 例**，443 行，
> **Java-only**——关停面 Node 侧没有对位物 ⇒ **不进 golden**、也不算对拍类），
> 另给 `ServerConfigurationWiringTest` 的那条装配用例补 **2 条断言**
> （`shutdownHook()` 非空 + 线程名字面量 `vector-qa-shutdown`，例数仍 **8**）。
> ⚠ 三份 golden 的 md5 **逐字未变**（本批零语料改动），见 `03-parity-testing.md` §3.40。
> **V8c（Spring 注册路径面）净增 1 个测试类 / 6 例** ⇒ **1977 → 1983**、**179 → 180 类**
> （server **46 → 47** 类、**578 → 584** 例）：新增 `VectorQaControllerMappingTest`（**6 例**，341 行，
> **Java-only**——注册路径 Node 侧没有对位物 ⇒ **不进 golden**、也不算对拍类），
> 主代码只改**一行注解** + 15 行注释（`VectorQaController` **104 → 119**）。
> ⚠ **它修的是一条只在真机上暴露的 bug**：V7 把方法级 `@RequestMapping` 写成绝对前缀，
> 与类级**拼接**成 `/api/vector-qa/api/vector-qa/**` ⇒ **19 个端点全部 404**，
> 而 L 段 182 例与 `VectorQaControllerTest` 8 例驱动的都是**直接构造**的
> `VectorQaHttpRequest`、**绕开了 Spring 的派发** ⇒ 三轮全绿都没发现（台账 **#276**）。
> ⚠ 三份 golden 的 md5 仍**逐字未变**（本批零语料改动），见 `03-parity-testing.md` §3.41。
> **V8d（Servlet 派发面 = `OPTIONS` 到底谁答）净增 1 个测试类 / 9 例** ⇒ **1983 → 1992**、**180 → 181 类**
> （server **47 → 48** 类、**584 → 593** 例）：新增 `VectorQaOptionsFilterTest`（**9 例**，310 行，
> **Java-only**——「谁在什么位置答这一发」Node 侧没有对位物 ⇒ **不进 golden**、也不算对拍类），
> 主代码新增 `server/web/VectorQaOptionsFilter`（**108 行**）+ `VectorQaController` **119 → 124**
> （抽出 `urlOf`，两面共用同一份 URL 拼法）。
> ⚠ **它修的是宿主机复验 V8c 时撞出的第二条真 bug**：`OPTIONS /api/vector-qa/tasks` 拿到
> **200 + `Allow`**（Spring 的 `HttpOptionsHandler` 截胡，`dispatch` 一次都不跑），
> 而契约要 **204 + 正好三条 CORS 头**；带 `Origin` 的真预检更是 **403** ⇒ **台账 #277 就此关闭**。
> 顺带修掉 V8c 留下的一条**假保险**（`isInstanceOf(HandlerMethod.class)` 对 `HttpOptionsHandler` 也成立）。
> ⚠ 三份 golden 的 md5 仍**逐字未变**（本批零语料改动，连续第四个），见 `03-parity-testing.md` **§3.42**。
> **V8e（wire 面 + 关停日志面）净增 2 个测试类 / 13 例** ⇒ **1992 → 2005**、**181 → 183 类**
> （server **48 → 50** 类、**593 → 606** 例）：新增 `ContentTypeWriterTest`（**9 例**，317 行）
> 与 `VectorQaLogSinkTest`（**4 例**，149 行），都 **Java-only**（「容器怎么序列化这个头」
> 「关停时刻哪个日志门面还活着」在 Node 侧都没有对位物 ⇒ **不进 golden**、也不算对拍类），
> 另给 `ServerConfigurationWiringTest` 补 **1 条断言**（`registry.logSink()` `isSameAs`
> `VectorQaLogSink.SYSTEM`，例数仍 **8**）。主代码新增 `server/web/ContentTypeWriter`（**155 行**）
> + `VectorQaController` **124 → 139** + `VectorQaLogSink` **60 → 84**，
> 另修 org-graph 侧两处同族：`AuditStreamController` **135 → 143**、`GraphBuilderToolsController` **+9**（纯 javadoc）。
> ⚠ **它修的是宿主机复验 V8d 时撞出的第三、第四条真 bug**：① CSV 下载与 SSE 的 `Content-Type`
> 在真机 wire 上**少一个空格**（Tomcat 把这个头解析成 `contentInfo` 再重新序列化，
> 四条标准 API 全部归一化 ⇒ 见 §5.6）；② 优雅关停**行为全对**但那行
> 「`[vector-qa] 关停：已取消在跑/排队作业 N 个`」**凭空消失**（`System.Logger` 经 JUL 到 logback，
> 而 `LogManager$Cleaner` 在关停时刻把 JUL 的 handler 全 `reset()` 掉了 ⇒ **桥被拆**）。
> ⚠ 三份 golden 的 md5 仍**逐字未变**（本批零语料改动，连续第五个），
> 见 `03-parity-testing.md` **§3.43 / §3.44**、台账 **#281–#283**。
> **V8f（关停双路径的并发面）净增 0 个测试类 / 2 例** ⇒ **2005 → 2007**、类数仍 **183**
> （server **50** 类、**606 → 608** 例）：给 V8b 那个 `VectorQaMaintenanceTest` 补两颗
> **并发交错**的钉子（**9 → 11 例**）——`hookAndDestroyPathRacingCancelOnlyOnce`
> 用 `CyclicBarrier` 让 hook 与 `destroyMethod` **同一毫秒**放闸、再用 `launcher.ignoreSigterm = true`
> 让 `runActive` **挂住**（子进程不退 ⇒ waiter 不清活跃位）⇒ **确定性**复现真机那个交错，
> 断 `signals` `containsExactly("SIGTERM","SIGKILL")`、日志 `containsExactly` **一行**、
> 盘上 `cancelled`、活跃位已清；`racingPathsClaimAnInFlightEmbeddingJobOnlyOnce`
> 是向量化那一侧的同款（**第二个观测点**，且不吃那 5 s）。主代码 **+73 行**
> （`VectorQaJobRegistry` **1202 → 1265**：`cancelAllInFlight()` 的**逐 job 认领** + `releaseClaims`；
> `VectorQaMaintenance` **178 → 188**：两处「天然幂等」的假 javadoc 据实纠正），
> **零新类 / 零新 `@Bean` / 零新依赖 / 零改 `pom.xml`**。
> ⚠ **它修的是宿主机复验 V8e 时撞出的第五条真 bug**：SIGTERM 时那行
> 「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」打了**两行**（同一毫秒、线程名
> `[tor-qa-shutdown]` 与 `[ionShutdownHook]`），而 §8.3 的验收判据是「**一行**」⇒ 见 §8.3。
> 根因是**两条关停路径同一毫秒并发** + `cancelTaskWork` 对活跃运行**不清** `runActive`
> （⚠ **V8b 写下的「`cancelAllInFlight()` 天然幂等」那条不变式只在顺序调用时成立**，
> 旧测试钉的正是顺序交错）。取消本身幂等 ⇒ **行为无害**，但 SIGTERM 与 5 s 等待各来一遍
> ⇒ **关停墙钟可能翻倍**。⚠ **别把 `cancelInFlight()` 改成 `synchronized`「顺手去重」**（见 §5.6）。
> ⚠ 三份 golden 的 md5 仍**逐字未变**（本批零语料改动，**连续第六个**），
> 见 `03-parity-testing.md` **§3.45**、台账 **#284**。
> **V8g（取消对 `pumpRuns()` 的原子性）净增 0 个测试类 / 1 例** ⇒ **2007 → 2008**、类数仍 **183**
> （server **50** 类、**608 → 609** 例）：给同一个 `VectorQaMaintenanceTest` 再补一颗
> **取消原子性**的钉子（**11 → 12 例**）——`cancellingTheActiveRunMustNotPumpTheQueuedOne`。
> 手法是给 `RecordingLauncher` 加一个 `signalDelayMillis` 旋钮（发完信号**卡在调用方线程里 400 ms**），
> 把原本只有几微秒的窗口**放大成必然命中**；断「关停期间 `launches` 里不许出现排队那条 runId」
> 与「两条运行**当场**都落 `cancelled`」。主代码 **+15 行**（`VectorQaJobRegistry` **1265 → 1280**），
> **零新类 / 零新 `@Bean` / 零新依赖 / 零改 `pom.xml`**。
> ⚠ **它修的不是用户报的 bug，而是跑 V8f 收尾门禁时撞出的一次间歇性失败**：
> `-Dtest=VectorQaMaintenanceTest` 的 11 例挂 1 例（`stopCancelsQueuedRunsAtOnceAndNeverLaunchesThem`
> 报 `expected: "cancelled" but was: "queued"`、整例 **10.04 s**）。三条自证——单跑那 1 例
> **0.379 s 全绿**、整类连跑 **10 次全绿**（≈1/11 间歇）、三份源码与 V8f 收尾**逐字节相同**
> （md5 / mtime 都对得上）⇒ 判定为**一直存在的竞态**，**不许靠复跑洗绿**（见 §5.6）。
> 根因是 V8f 把「认领」放进 `lock`、「按 `taskId` 逐个取消」留在**锁外**：取消**活跃**那条 ⇒
> waiter 走 `finishRun` 清掉 `runActive` ⇒ **`pumpRuns()`** 把**排队**那条提起来**真启动**；
> 第二轮 `cancelTaskWork` 若恰好在 `job.child` 还没赋值那一刻看到它 ⇒ 置了 `cancelled` 却
> **一发 `terminate()` 都发不出去** ⇒ ① 关停期间白起一个子进程（真机上是孤儿，靠 worker 的
> 父 PID 看门狗 ≤3 s 自退）② 盘上停在 `queued`（要等下次 `StartupReconciler` 收敛成 `interrupted`）
> ③ 测试 `awaitIdle` 空转满 10 s。修法是**认领 + 取消并进同一次 `synchronized (lock)`**
> （可重入、段内无任何等闩动作）；⚠ **`await(active.exited, KILL_WAIT_MILLIS)` 与升级 SIGKILL
> 刻意留在锁外**——挪进去就是**自锁**（反向验证 `G02` 实测 5 红、整类 81.32 s）。
> **Node 侧没有对位物**（单线程 ⇒ 那个循环天生原子）⇒ 这一面**零 golden 覆盖、零语料改动**。
> ⚠ 三份 golden 的 md5 仍**逐字未变**（本批零语料改动，**连续第七个**），
> 见 `03-parity-testing.md` **§3.46**、台账 **#286**。
> **V8h（关停日志必须赶在 logging teardown 之前写完）净增 0 个测试类 / 1 例** ⇒ **2008 → 2009**、类数仍 **183**
> （server **50** 类、**609 → 610** 例）：给同一个 `VectorQaMaintenanceTest` 再补一颗
> **关停顺序**的钉子（**12 → 13 例**）——`theLatePathMustNotReturnBeforeTheShutdownLogLineIsWritten`。
> 手法是给 `CollectingLogs` 加 `enteredShutdownLine` / `logDelayMillis` 两个旋钮：让后到那一路
> 一进关停就把**写那行日志的动作延迟**，再断「后到那一路返回时那行**已经写出去了**」。
> 主代码 **+123 行**（`VectorQaMaintenance` **188 → 296**：「**关停轮次闩**」= `roundLock` + `roundLatch`
> + `enterRound()` / `exitRound()` + 上界常量 `ROUND_JOIN_MILLIS` ≈ **11 s**；`VectorQaLogSink` **84 → 99**：
> 据实补上「换了 SLF4J 也**不**保证接收方那一刻还活着」那条边界），
> **零新类 / 零新 `@Bean` / 零新依赖 / 零改 `pom.xml`**，且 `VectorQaJobRegistry` **一行未改**。
> ⚠ **它修的是宿主机复验 V8f/V8g 时撞出的第六条真 bug**：行为面**全对**（作业真 `running` 时 SIGTERM ⇒
> 父进程 12 s 内退、盘上 `cancelled` + `已取消` + 无 `pid` 键、零孤儿、重启 reconcile 正常），
> 但那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」从 stdout **彻底消失**
> （`grep -c` = **0**、整个关停阶段无任何输出），而 §8.3 的判据是「**恰好一行**」。
> ⚠ 用户猜的两条（「日志路径没走到」/「logback 没 flush」）**都被实证否证**：真 JVM 探针的 trace 里
> `logSink.info` **确实被调用了**、`cancelled == 1`，而那行**没落到 stdout** ⇒ 是**发生顺序**问题。
> 根因：`logging.register-shutdown-hook` **缺省 `true`** ⇒ `LogbackLoggingSystem.getShutdownHandler()`
> （字节码就是 `LoggerContext.stop()`）挂在 Spring 的 `SpringApplicationShutdownHook.run()` 的**第 ③ 步**，
> 而 `destroyMethod` 跑在**第 ① 步**（`closeAndWait` 同步关上下文）里面 ⇒ V8f 的逐 job 认领让
> **hook 那一路几乎总是先抢到**作业（它没有关上下文的开销、天生有 head start）⇒ `stop()` 数到 **0**、
> **毫秒级返回** ⇒ `context.close()` 立刻走完、logback 在 **t+ε** 被停 ⇒ hook 那一路 **t+5 s** 写的
> 那行**落进死 appender**。⚠ **V8e 时看得见（两行）恰恰是因为两路各跑完整一轮、`stop()` 把
> `context.close()` 阻塞了 ~10 s；V8f 修掉「两行」时顺手拆掉了这个隐性副作用。**
> 修法是「**关停轮次闩**」：**后到那一路必须 join 先到那一路的完整一轮（含日志语句本身）才返回**
> ⇒ `stop()` 把 `context.close()` 挡住 ⇒ logback 还活着 ⇒ 那行**必然落盘、且只有一行**。
> join **有上界**（≈ **11 s** ≪ Spring 自己的 10 min）、join 之后**仍跑自己那一遍**
> ⇒ 不重开 V8f 拒绝掉的「一次性闸门」那个洞（反向验证 `H03` 实测 RED）。
> ⚠ **沙箱内已用真 JVM + 真 `SIGTERM` 探针确定性钉住**：修前 `grep -c` = **0**、修后连跑三次都是 **1**，
> 且**墙钟没翻倍**（`5.0217 s` → `5.0244 / 5.0239 / 5.0232 s`）⇒ **宿主不需要新步骤**（见 §8.3）。
> ⚠ **Node 侧没有对位物**（单线程 + `console.log` **天生直达 stdout**，既没有「两条关停路径」、
> 也没有「框架会在关上下文之后把日志系统停掉」这回事）⇒ 这一面**零 golden 覆盖、零语料改动**。
> ⚠ 三份 golden 的 md5 仍**逐字未变**（本批零语料改动，**连续第八个**），
> 见 `03-parity-testing.md` **§3.47**、台账 **#288**。
> ⚠ 那 6 例现在仍**整类自跳过**：`@BeforeAll` 里的
> `Assumptions.assumeTrue(resolveDataDir() != null)` 找的是**工作区外**的
> `/lqh/code/graph-builder/data`，那个目录已不存在 ⇒ 本节 `mvn -B test` **不再需要**
> `-Dgraphbuilder.parity.dataDir` override，且 `Skipped` 计数仍是 **0**（JUnit 5 把「容器级
> assumption 失败」记成**没跑**而不是**跳过**）。**上线前应恢复这 6 例**（见 §3 末尾的遗留）。
> 批次 2C-1 / 2C-2a / 2C-2b-1 / 2C-2b-2a /
> **2C-2b-2b** / **3A** / **3A-2** / **3B-1** / **3B-2** / **3C-1** / **3C-2** / **3D-1a** /
> **3D-1b** / **3D-2a** / **3D-2b** / **3D-3** / **3E-1** / **3E-2** / **V1a**（vector-qa 存储层）/
> **V1b**（vector-qa 文本抽取层）/ **V2a**（vector-qa 的 CSV 通道）/
> **V2b**（vector-qa 的 xlsx 通道）/ **V3a**（vector-qa 的数值核）/
> **V3b-1**（vector-qa 的前置纯函数）/ **V3b-2**（vector-qa 的文本体检）/
> **V3b-3**（vector-qa 的易混淆 ID 对与判定汇总）/
> **V3b-4**（vector-qa 的库内质检主体）/ **V3b-5**（vector-qa 的 CSV 导出面）/
> **V4**（vector-qa 的库外评测）/ **V5**（vector-qa 的向量化编排）/ **V6**（vector-qa 的计算子进程）/
> **V7**（vector-qa 的 HTTP 路由面 = `routes/vector-qa.js` 整文件、19 个端点）/
> **V8**（vector-qa 路由面的反向验证，**纯验证批**）/
> **V8b**（vector-qa 的父进程关停面：shutdown hook + `cancelAllInFlight()`，**零新增依赖**）/
> **V8c**（vector-qa 的 Spring 注册路径面：修双前缀 bug，**只改一行注解**）/
> **V8d**（vector-qa 的 Servlet 派发面：`OPTIONS` 由 `VectorQaOptionsFilter` 在进 `DispatcherServlet`
> 之前答，用的是既有的 `spring-web` `OncePerRequestFilter`）
> 都**零新增依赖**
> （图后端只读内核是纯函数，评测集的十二个导出只用 Jackson + JDK NIO 且**不需要 `LlmClient`**，
> 向量化编排（`embedAll` / `embedQueries` / 断点续算 / 缓存一致性抽检）只用 Jackson + JDK NIO
> 且**自己一行都不出网**（出网仍走既有的 `core/embedding/EmbeddingService`，经新接口
> `VectorQaEmbeddingPort` 只读转交），
> 抽取地基的分块与摘要只用 Jackson、断点缓存与进度表只用 JDK NIO，
> 源模型构建与路径前缀建树的六个导出只用 Jackson（**纯函数、零 I/O ⇒ 宿主无需注册任何 SPI**，
> 与 2D-2 的 `DocumentTextExtractor` 不同），
> `GraphExtractor` 的 23 个确定性方法也只用 Jackson（日志走可注入的 `GraphExtractor.LogSink`，
> 默认 JDK `System.Logger` ⇒ **宿主同样无需注册任何 SPI**；想接管抽取日志就覆盖这个接缝），
> **3D-2b 的 7 个出网方法同样零新增依赖**：出网经 3A 已收口的 `LlmClient` 抽象，
> 由新类 `core/extract/RoutedExtractorLlm.java`（237 行）承接；退避、时钟与 worker 池分别是
> `Sleeper` / `Clock` / `Executor` 三个**构造参数接缝**，生产用 `Thread.sleep` / `Instant.now` /
> 固定线程池，对拍注入记录器与单线程 FIFO executor ⇒ **测试一行真网络与真睡眠都没有**。
> ⚠ 宿主装配时给 `Executor` 的**线程数不必等于** `concurrency`：抽取的并发上限由
> `clampConcurrency`（`max(1, min(Number(opts.concurrency) || 3, 8))` 再 `ceil`）决定，
> `POST /extract` 传的是 **5**；给更宽的池不会更快（上限 8），给更窄的池则退化成串行，
> **产物不变**（调用序恒为 doc 下标序，见 `03-parity-testing.md` §3.22 的 R 段），
> 向量库、embedding、HugeGraph 客户端与两个后端主体都走 `HttpTransport` SPI；
> Neo4j 通道同样走这个 SPI，只是落到 Neo4j 的 HTTP tx 端点上；
> `HugeGraphBackend` / `Neo4jBackend` 的运维告警用 JDK 自带的 `System.Logger`；
> **V1a 的 `core/vectorqa/` 四个类只用 Jackson + JDK NIO/`MessageDigest`/`SecureRandom`**
> ——数据根是**构造参数**（core 不读 `VECTOR_QA_DATA_DIR`，宿主在 server 侧把
> `vector-qa.data-dir` 注进来），时钟与随机源也是构造参数 ⇒ 宿主**无需注册任何 SPI**；
> **V1b 的三个类同样是纯 Jackson + JDK**——`VectorQaSheet`/`VectorQaConfig`/`VectorQaTexts`
> 全是**纯函数**，连 NIO 都不碰，D 段对拍用不到数据根/时钟/随机源三个接缝
> ⇒ 宿主**同样无需注册任何 SPI**，只把已解析好的工作表塞进去即可；
> **V2a 的四个新类也仍然是纯 core、零新增依赖**——`VectorQaWorkbook`（`{sheets}` 壳 +
> `summarizeSheets` / `getSheet`）、`VectorQaCsv`（`readCsv` 的 Buffer 与字符串两条通道）、
> `VectorQaTextFormatException`（带 `branch()` 的拒绝异常）与 `core/text/JsUtf8`
> （WHATWG UTF-8 解码，台账 #227）**连 NIO 都不碰**，入参就是字节或字符串
> ⇒ 宿主**同样无需注册任何 SPI**。⚠ 但**别把它当成「Java 的 CSV 解析器」复用**：
> 它复刻的是 **SheetJS 在 `{type:'string', raw:true}` 下会怎么走**（四层分发，
> 见 `03-parity-testing.md` §3.28），与 `core/text/CsvParser`（org-graph 的**严格**逗号解析）
> **语义相反**，同一份输入给出的结论可以完全不同；
>**V2b 引入了第二个 SPI**：`server/spi/WorkbookReader` + 默认实现
> `server/adapter/PoiWorkbookReader`，装配在**独立的** `WorkbookReaderConfiguration`
> （`@ConditionalOnClass(XSSFWorkbook.class)` + `@ConditionalOnMissingBean(name = "workbookReader")`，
> 与 2D-2 的 `DocumentTextExtractor` 同一套路，但**刻意不与 `PoiDocumentExtractorConfiguration`
> 合并**：两者的退避条件将来可能分家，合并会让「宿主只想换 xlsx 读取」变成「顺便换掉文档抽取」）。
> ⚠ **`WorkbookReader` 与 `DocumentTextExtractor` 不能互换**——前者要 `cell.v` 的**原始值**
> （vector-qa 按 `typeof` 判「数值型 ID 可能已丢前导零」，日期还要保持序列号），
> 后者要 `cell.w` 的**渲染值**（`/parse-document` 给人看的预览文本，走 SSF）；
> 同一份 `sample-formats.xlsx` 在两边的产物**完全不同**，这是刻意的（§4）。
> ⚠ **宿主排除 POI 时**：`workbookReader` Bean 不装配 ⇒ vector-qa 的上传端点在 V7b 落地后
> 会按 `NotPorted.capability(...)` 回**条件性 501**（与 `/parse-document` 同口径），
> 而 `/parse-document` 的 xlsx/docx 两条通道同时退回 501；
> ⚠ 原先计划的「`readCsv` 的 `zip` / `cfb` 两支改成转交 POI」**已证伪、没有执行**（台账 **#231**：
> Node 那两支自己也抛，转交反而制造新分叉）⇒ 两支**保持明确拒绝**，与宿主有没有 POI 无关）；
> **V3a 回到纯 core、连一个覆盖点都没加**：`core/vectorqa/VectorQaMaths`（**399 行**，
> `cosineToRows` / `cosineOfRows` / `normalizeVector` / `quantile` / `describeSorted` /
> `describeValues` / `makeFineHistogram` / `histogramIndex` / `round4` 九个纯函数 +
> `EXACT_PAIR_LIMIT` / `HIST_BIN` / `HIST_BINS` / `FINE_BINS` / `FINE_SCALE` 五个常量；
> ⚠ **V3b-3 又提成了一个公共方法** `sortValues(double[])`——见下）
> 与 `VectorQaDataset`（188 行，`buildDataset`）**只用 Jackson + JDK 的 `Math` / `Arrays`**
> ——没有 IO、没有时钟、没有随机源、没有出网，`@Bean` 装配总数仍 **19**、
> Bean 覆盖点仍 **17** 个（§4 的表一行没变）。⇒ **宿主升级时无需改任何装配**，
> 与 V2b 那批「要确认 POI 在不在」的运维动作**没有关系**。
> ⚠ 但有一条**宿主不可见的红线**要转告维护者：数值核是 vector-qa 全部
> 分数 / 分位数 / 直方图字段的**唯一来源**，改它等于改前端报告 ⇒ 任何改动都必须
> 重跑 `parity/dump-vectorqa.js` 并过漂移门禁（README 的 bash 块是单一事实来源），
> 尤其是 `round4` 的**乘除顺序**（台账 **#234**：「先除后舍」与「先乘后舍」在
> `|v| ≥ 1e11` 上分叉）与 `HIST_BINS` **不许写死成 `100`**——它是从 `HIST_BIN` 算出来的
> （`(int) JsNumbers.round(2.0d / HIST_BIN)`，对齐 Node 的 `Math.round(2 / HIST_BIN) - 1`），
> 台账 **#235**：写死成同一个值**可证明等价**（`2/0.02` 的精确商在 ulp 下舍入到恰好 `100.0`），
> 但会把「分箱数由分箱宽度决定」这层依赖藏起来，改 `HIST_BIN` 时会静默失配；
> **V3b-1 与 V3a 同型：纯 core、连一个覆盖点都没加**——`core/vectorqa/VectorQaEquivalence`
> （370 行，等价 ID 四件套）/ `VectorQaRunParams`（327 行，运行参数归一）/ `VectorQaChecks`
> （363 行，排序与判定那半边）**只用 Jackson + JDK 的 `Pattern` / `LinkedHashMap`**
> ——没有 IO、没有时钟、没有随机源、没有出网，`@Bean` 装配总数仍 **19**、
> Bean 覆盖点仍 **17** 个（§4 的表一行没变）、无条件 501 仍 **0**、
> `/api/vector-qa/**` 仍**一个端点都没有**（404，V7a/V7b 才有）。
> ⇒ **宿主升级时无需改任何装配、无需注册任何 SPI**。
> ⚠ 唯一的跨面改动是把 `core/json/JsonValues.isJsWhitespace(char)` 从**包私有**改成
> **`public`**：`parseEquivalenceText` 的分隔符集是 `/[；;，,、\s]+/`，而 JS 的 `\s` 与
> `Character.isWhitespace` 在 `U+00A0` / `U+FEFF`（JS 算空白、Java 不算）与
> `U+001C`–`U+001F`（反过来）上**不同** ⇒ 另抄一份宽窄不同的空白表必然漂移
> （台账 **#148** 已吃过一次亏）。⚠ 这是**放宽可见性**，不是新增能力，
> 宿主的既有代码不受影响；如果宿主自己有一份 JS 空白判定，建议直接复用这个方法。
> ⚠ 另有一条**宿主不可见的红线**要转告维护者：这一批把**用户直接看得见的中文文案**
> 搬进了 Java——五条运行参数错误文案、四条判定状态文案、`nearestCombos` 的三种 `label`、
> 等价 ID 的两条告警文案（含「最多列 20 个 + `" …"`」这个截断口径）。它们由
> G0 段 **159 例** golden + **13 条**机械抽取源码串 + **17 个** Java-only 断言三重钉住，
> 改动前必须重跑 `parity/dump-vectorqa.js` 并过漂移门禁；反向验证 **93 处 → 90 RED + 3 条
> 可证明等价**（见 `03-parity-testing.md` §3.31、台账 **#237–#244**）。
> **V3b-2 第三次连续纯 core，但多出一个共享工具类**——`core/vectorqa/VectorQaTextChecks`
> （420 行，`checks.js:900–:976` 的 `textChecks` + `:27` 的 `PLACEHOLDER_RE`，合计只有
> **≈78 行 Node** ⇒ **≈6.9×**，是本工程目前放大率最高的一批）
> **只用 Jackson + JDK 的 `Pattern` / `TreeMap` / `LinkedHashMap`**——没有 IO、没有时钟、
> 没有随机源、没有出网，`@Bean` 装配总数仍 **19**、Bean 覆盖点仍 **17** 个（§4 的表一行没变）、
> 无条件 501 仍 **0**、`/api/vector-qa/**` 仍**一个端点都没有**（404，V7a/V7b 才有）
> ⇒ **宿主升级时无需改任何装配、无需注册任何 SPI**。
> ⚠ **但这一批新增了 `core/json/JsObjectKeys`（118 行），它不属于 vector-qa**：
> 它算的是 JS 对象**自有属性键**的枚举顺序（ECMAScript `OrdinaryOwnPropertyKeys`——
> 数组索引键先出并按**数值**升序、其余保插入序、去重；`MAX_ARRAY_INDEX = 2^32-2`，
> 规范**刻意排除** `2^32-1`）。为什么必须有它：`JSON.stringify` 按这个顺序写键，
> 而 Jackson 的 `ObjectNode` 一律保**插入序** ⇒ 只要键集来自**用户数据**，两侧就分叉
> （台账 **#236** 的生成器纪律 12 只解决了「语料侧记成有序数组」，Java 侧仍要能算出同一个顺序）。
> 首个调用方是 `VectorQaTextChecks` 的两处：`summary.fieldMissing`（键 = **表格列名**）与
> `summary.textCountByKind`（键 = `config.fields[].kind`）——电子表格里叫 `0` / `10` / `2024`
> 的**数字表头**完全可能。⇒ **第一个非 vector-qa 的调用方应当直接复用 `JsObjectKeys`**，
> 不要再抄一份宽窄不同的键序表（同 `JsonValues.isJsWhitespace` 的口径，台账 **#148**）。
> ⚠ 另一条**宿主不可见的红线**：这一批又把**用户直接看得见的中文文案**搬进了 Java——
> 三条 `reasonLabel`（`占位词（未向量化）` / `与功能名称相同` / 模板串 `少于 N 字`，
> ⚠ `N` 是**归一之后**的 `minTextLength`）、三个 `reason` 取值（**下划线**，
> 而 `summary.thin` 的计数字段是**驼峰**）、以及 **`placeholderXX` 的大写 `XX`** 与
> `summary.thin.short` 这个键名（Java 侧 `short` 是保留字 ⇒ record 组件叫 `shortRows`、
> JSON 键仍写 `short`）。它们由 I 段 **57 例** golden + **2 条**机械抽取源码串
> （`placeholderReSource` / `textChecksSource`）+ **8 个** Java-only 断言三重钉住，
> 改动前必须重跑 `parity/dump-vectorqa.js` 并过漂移门禁；反向验证 **57 处 → 56 RED + 1 条
> 可证明等价**（见 `03-parity-testing.md` §3.32、台账 **#245–#248**）。
> ⚠ 台账 **#245** 值得单独转告维护者：**生成器也会错**，而漂移门禁**照不出来**——
> `JSON.stringify` 会**静默丢掉**值为 `undefined` 的键（既不写 `null` 也不留缺键标记），
> 于是「夹具少传了一个字段」会让 golden 变成「合法但钉着不存在的行为」，
> 结果是 **Java 侧红、Node 侧绿、门禁全绿**。现在生成器里有一道**递归**的
> `assertNoUndefined(value, path)` 守卫（**生成器纪律 13**）⇒ 再出现这类问题会当场抛。
> **V3b-3 第四次连续纯 core，而且连一个共享工具类都没新增**——`core/vectorqa/VectorQaPairs`
> （**1399 行**，`checks.js` 的 `buildPairs`（`:669–:806`）/ `summarizeJudged`（`:809`）/
> `byIdAccuracy`（`:831`）/ `idTierOf`（`:853`）/ `idTierLabel`（`:860`）/ `idHealth`（`:868`）/
> `wrongByRank`（`:890`）七个函数 + `:29–:47` 的九组常量，合计 **≈237 行 Node** ⇒ **≈5.9×**）
> **只用 Jackson + JDK 的 `LinkedHashMap` / `ArrayList` / `Map.Entry`**——没有 IO、没有时钟、
> 没有随机源、没有出网，`@Bean` 装配总数仍 **19**、Bean 覆盖点仍 **17** 个（§4 的表一行没变）、
> 无条件 501 仍 **0**、`/api/vector-qa/**` 仍**一个端点都没有**（404，V7a/V7b 才有）
> ⇒ **宿主升级时无需改任何装配、无需注册任何 SPI**。
> ⚠ **但这一批动了一处既有的公共 API**：`VectorQaMaths.describeValues` 的排序核被**提成**
> **公共** `VectorQaMaths.sortValues(double[])`（384 → **399 行**，`describeValues` 改为委托它）。
> 为什么必须共享：Node 侧 `buildPairs` 的 `correctMargins.sort()` 与 `runChecks` 的
> `interVals.sort()` 都是 `Float64Array.prototype.sort`（**数值序**，与 `Arrays.sort(double[])`
> 一致，但**与 `List<Double>.sort` 的 `compareTo` 在 `-0.0` / `NaN` 上不同**，红线 #5）⇒
> 两处必须走**同一份**实现，V3b-4 的 `interVals` 直接复用它，不要再抄一遍。
> ⚠ **另有一条宿主自己调 `buildPairs` 时会踩的隐式前置条件**（台账 **#249**）：
> 留一法行的 `bestOtherId` **非空**时，`bestOtherKinds` **必须**非 `null`——
> Node 侧在 `checks.js:765` 的 `ka.join("/")` 抛 `TypeError`，Java 侧 `String.join` 抛 **NPE**。
> **这是预期行为，不许兜成空表**（兜了就与 Node 分叉，而且会把「上游漏填 kinds」这个真 bug 藏起来）。
> H 段用 **2 条 `throws` 用例**看守；生成器的 `loo()` 让 `bestOtherKinds` 的缺省
> **跟着** `bestOtherId` 走，正是为了把这条前置条件显式化。
> ⚠ 还有一条**用户直接看得见的中文文案**红线：这一批把 `DIAGNOSES` 五级的 `label` + `action`、
> `TIER_LABELS` 三级（必须处理 / 建议处理 / 酌情处理）、`EVIDENCE_LABELS` 四条
> （完全相同 / 无法区分 / 误判 / 领先幅度偏低）、`idTierLabel` 的五个 ID 分级文案
> （全错 / `准确率低于 N%` 模板串 / 部分错 / 全对 / 无法评测）全搬进了 Java。
> 它们由 H 段 **95 例** golden + **16 条**机械抽取源码串 + **11 个** Java-only 断言三重钉住，
> 改动前必须重跑 `parity/dump-vectorqa.js` 并过漂移门禁；反向验证 **96 处 → 92 RED + 4 条
> 可证明等价**（见 `03-parity-testing.md` §3.33、台账 **#249–#251**）。
> ⚠ 台账 **#250** 值得单独转告维护者：**这是本工程第一次「Java 侧先红、golden 是对的」**——
> `ConflictTally` 的 `count` 初值一度写成 `1`，而循环里又无条件 `tally.count++`
> ⇒ 冲突列每种组合**整体多 1**（Node 是 `{count: 0}` 后 `c.count++`，新建与命中**同一条**自增）。
> 它是**保序缺陷**：只在「同一种 kind 组合出现 ≥2 次」时显形，而且**只有逐字全比才抓得住**
> （H 段的编码纪律 1 因此是「产物不编码、直接逐字全比」，不做任何投影或摘要比较）。
> **V3b-4 第五次连续纯 core，而且连一个共享工具类都没新增**——`core/vectorqa/VectorQaChecks`
> （363 → **1390 行**）补齐 `checks.js:371–:658` 的 `runChecks`（**288 行**，十项明细一次算完），
> 另加两个新类 `VectorQaMatrixWriter`（**157 行**，`openMatrixWriter`）与 `VectorQaCsvExport`
> （**45 行**，本批只装 `csvCell`；⚠ 类名**不能**叫 `VectorQaCsv`，那个名字 V2a 已用于**读入**方向），
> 合计 **1229 行新写主代码**对应 **≈300 行 Node** ⇒ **≈4.1×**（比 V3b-3 的 5.9× 低，
> 因为 `runChecks` 大量复用 F / G0 / H 三段已落地的数值核与判定函数）。
> **只用 Jackson + JDK 的 `Files` / `Arrays` / `LinkedHashMap` / `LinkedHashSet`**——
> 矩阵写盘走 `Files.newByteChannel` + `ATOMIC_MOVE` 改名，没有时钟、没有随机源、没有出网，
> `@Bean` 装配总数仍 **19**、Bean 覆盖点仍 **17** 个（§4 的表一行没变）、无条件 501 仍 **0**、
> `/api/vector-qa/**` 仍**一个端点都没有**（404，V7a/V7b 才有）
> ⇒ **宿主升级时无需改任何装配、无需注册任何 SPI**。
> ⚠ **这一批关闭了红线第 8 条**（`EXACT_PAIR_LIMIT = 30_000_000` 的**近似降级分支本体**）：
> 三千万对的阈值造不出真语料 ⇒ 生成器把 `checks.js` **再复制一份**、只把那一行阈值换成 **3**
> 后 require 副本，Java 侧走 `runChecks` 的**五参重载**（`exactPairLimit`）。
> ⚠ **转告维护者：第五个参数是只为对拍开的缝**——生产路径请一律用两参或四参重载
> （它们恒传 `VectorQaMaths.EXACT_PAIR_LIMIT`）；手工传一个小值会让大数据集**悄悄走近似通道**
> （`summary.distribution.method` 从 `exact` 变成 `histogram-1e-4`、多出一个 `approximate: true`），
> 分位数与 `interAboveIntraMedian` 都会与 Node 分叉。`docs/05` §12 的 **R3 已翻 ✅**。
> ⚠ **另有一条宿主自己写矩阵消费者时会踩的字节级契约**（台账 **#252**）：相似度矩阵的
> 前两行表头是「**两个**空单元格 + 每个条目一列」（Node 的 `['', '', …].join(',')`），
> Java 侧一度写了**三个**前导逗号 ⇒ 整张表**列错位**而文件照样能打开、不抛任何异常。
> 其余四条口径同样逐字钉住：**BOM 只在文件开头一次**、**行尾恒 CRLF**、
> 相似度恒 `JsNumbers.toFixed(x, 6)`（⚠ `String.format` 在中点上会给出另一半：
> `0.1234565` 必须是 `0.123456`）、以及**先写 `.tmp` 再 `ATOMIC_MOVE` 改名**
> （`abort()` 删 tmp，`runChecks` 主循环抛错时走这条 ⇒ 正文件永不落地）。
> ⚠ 还有一条**用户直接看得见的中文文案**红线：`SEVERITY_LABELS` 三档
> （明显 / 较明显 / 轻微）与 `SEVERITIES` 的**顺序**（它决定 `summary.outliers`
> 三个计数键的键序）全搬进了 Java，由 G 段 **32 例** golden + **4 条**机械抽取源码串
> + **13 个** Java-only 断言三重钉住；反向验证 **74 处 → 70 RED + 4 条可证明等价**
> （见 `03-parity-testing.md` §3.34、台账 **#252–#253**）。⚠ #253 里有一条值得单独转告：
> **golden 也有结构上照不到的东西**——`JSON.stringify(NaN)` 与 `Json.jsNumber(NaN)`
> 都折成 `null`，所以「`rate` 的零除保护」这类变异**逐字比永远抓不住**，
> 只能靠 Java-only 断言直接钉对象层（`NearestSummary.rate() == null`）。
> **V3b-5 第六次连续纯 core，而且是「零新类」的一批**——只把 `core/vectorqa/VectorQaCsvExport`
> 从 **45 行**扩到 **668 行**（对应 `checks.js:975–:1026` 的 **52 行 Node**：`toCsv` / `pct` /
> `directionText` / `conflictText` / `evidenceText` / `BY_ID_COLUMNS` / `DETAIL_COLUMNS`），
> **623 行新写主代码**对应 52 行 Node ⇒ **≈12.0×**（本工程**分母有意义**的批次里最高：
> 这一面**全是契约、没有一行是算法**——**101 列**的列序与中文表头逐列写死）。
> **只用 JDK**（`List` / `Map` / `LinkedHashMap` / `Pattern` / `Function`），连 Jackson 都不需要
> ⇒ `@Bean` 装配总数仍 **19**、Bean 覆盖点仍 **17** 个（§4 的表一行没变）、无条件 501 仍 **0**、
> `/api/vector-qa/**` 仍**一个端点都没有**（404，V7a/V7b 才有）
> ⇒ **宿主升级时无需改任何装配、无需注册任何 SPI**。
> ⚠ **转告维护者：`checks.js` 到此整文件清零**（1061 行全部有 Java 对应物，账面余额的据实修正见
> `05-vector-qa-migration-plan.md` §8.1）；下一批 **V4** 转 `evaluate.js`（172 行），
> 它会**直接复用** `VectorQaCsvExport.BY_ID_COLUMNS`（Node 侧 `evaluate.js:167` 就是
> `C.BY_ID_COLUMNS.concat([['topkHits', '前k名命中']])`）⇒ **改这个常量会同时影响库内质检的
> `looById` 与库外评测的 `oosById` 两张表**，别当成一处局部改动。
> ⚠ **这条转告在批次 V4 已经兑现**，见下面那一段。
> ⚠ 另有一条**宿主写 CSV 消费者时会踩的口径**：导出的 `null` 有**三种写法**——
> `accuracy` 列走 `pct`（折成**空串**）、`meanMargin` **不带** getter（`null` 由 `csvCell` 兜成空串）、
> 而 `evidence` 列的两个得分是**模板插值**（写成字面量 `null`）；K 段 **30 例**逐条钉住，
> 反向验证 **89 处**（结论见 `03-parity-testing.md` §3.35、台账 **#254–#257**）。
> **V4 第七次连续纯 core，但不再是「零新类」**——新增主类 `core/vectorqa/VectorQaEvaluate`
> （**1013 行**，对应 `evaluate.js` 的 **161 行代码**、整文件 172 行 ⇒ **≈6.3×**）：
> `parseTestset` / `runEvaluate` / `rejectionSweep` 三个函数 + evaluate 自己那份
> `DETAIL_COLUMNS`（**3 张表 / 35 列**：oos 15 / oosById 11 / oosReject 9）+ 十个 record 与
> `Rejectable` 一个接口。**只用 Jackson + JDK**（`List` / `Map` / `LinkedHashMap` / `Pattern` /
> `ArrayList` / `Collections`），没有新 SPI、没有新 Bean
> ⇒ `@Bean` 装配总数仍 **19**、Bean 覆盖点仍 **17** 个（**§4 的表一行没变**）、无条件 501 仍 **0**、
> `/api/vector-qa/**` 仍**一个端点都没有**（404，V7a/V7b 才有）
> ⇒ **宿主升级时无需改任何装配、无需注册任何 SPI**。
> ⚠ **转告维护者（承 V3b-5 那条）：`VectorQaCsvExport.BY_ID_COLUMNS` 现在真的有两个消费者**——
> 库内质检的 `looById`（经 `lift` 换行类型）与库外评测的 `oosById`（**直接 `addAll`，同一批
> `Column` 实例**、不换行类型）⇒ **改这个常量会同时改两张表**；J 段的 Java-only 断言用
> `isSameAs` 把「同一批实例」这件事钉住了（连 `widen` 抬进 `DETAIL_COLUMNS` 的副本一起钉）。
> ⚠ 另一条**跨类可见性**的转告：`VectorQaCsvExport.joinTopk` 自 V4 起是**包内可见**
> （不再是 `private`），因为 `VectorQaEvaluate.detailCsv` 要委托 `toCsv`、而 `oos.topk`
> 那一列的 getter 要调它；`lift` / `joinConfused` / `joinEvidence` **仍是 private**
> ⇒ 同包内新增类时别把这条放宽当成惯例。
> ⚠ 还有一条**用户直接看得见的口径**：`top1Score`（表头「第一名最高余弦」）是**第一名 ID 的
> 最高余弦**（`.max`）而**不是**运行参数里那个聚合分 ⇒ 缺省（`max`）与 `topkMean` 聚合下
> 两者**全等**、**`vote` 聚合下分道扬镳**（而且不保证谁大）；前端若把这一列当「得分」排序，
> 与 `summary.judged` 的判定口径**不是同一个量**。J 段 **53 例**逐条钉住，
> 反向验证 **115 处 → 109 RED + 6 条可证明等价（ⓒ）**（第一轮 99 RED + 16 GREEN；16 条里
> **10 条是语料缺口** ⇒ 补 **9 例** golden 后全部转红，**6 条给出等价证明**；累计
> **565 → 680 处** = **657 RED + 23 ⓒ**，「跑绿先怀疑夹具」累计 **103 → 119**）
> （结论见 `03-parity-testing.md` §3.36、台账 **#258–#259**）。
> ⚠ **一条给宿主/CI 的转告**：补的 9 例里有一条新语料 **MF1**（`docs/03` §3.36），它是
> 「一个 `item` 的 `fields` 有两个候选列」的**唯一**可观测语料 ⇒ 日后若有人想「统一」
> `libraryIdx` 的构造（比如改用 `stream().filter()`），**别删这一例**：它看守的是
> 「命中多列的条目**只入库一次**」这条口径，而这条口径在 `max` 聚合下**看不出来**。
> **V5 第八次连续纯 core，而且是「零新 Bean · 零新 SPI 注册」的一批**——新增主类
> `core/vectorqa/VectorQaEmbed`（**517 行**）+ **三个原计划里没有的类**：`VectorQaException`
> （**135 行**，`embed.js` 的 `class VectorQaError extends Error` ⇒ 五个 `code` + `statusCode`
> + `jsString()`）、`VectorQaEmbeddingPort`（**62 行**，对 `EmbeddingService` 的**三方法**只读接口）、
> `VectorQaEmbeddingAdapter`（**52 行**，默认实现，三个方法逐一委托）= **766 行**，对应
> `tools/vector-qa/embed.js` 的 **103 行代码**（整文件 134 行）⇒ 按整文件算 **≈5.7×**、
> 按代码行算 **≈7.4×**。**只用 Jackson + JDK NIO**（`segmentHash` 走既有的 `Json.sha256Hex`，不自己碰 `MessageDigest`），
> `embed.js` 到此**整文件清零**（`embedAll` / `embedQueries` / `segmentHash` / `segFile` /
> `EMBED_SEGMENT_SIZE=100`）⇒ `@Bean` 装配总数仍 **19**、Bean 覆盖点仍 **17** 个
> （**§4 的表一行没变**；已 grep 复核 `GraphBuilderServerConfiguration` 的 `@Bean` 实测仍是 **19**、
> server 侧 **42** 个测试类 / **358** 例一个未增）、无条件 501 仍 **0**、
> `/api/vector-qa/**` 仍**一个端点都没有**（404，V7a/V7b 才有）
> ⇒ **宿主升级时无需改任何装配、无需注册任何 SPI**。
> ⚠ **本节最该转告的一条**：`VectorQaEmbeddingPort` 是**普通接口**、`VectorQaEmbeddingAdapter`
> 是**普通类、尚未装配成 Bean**（它靠构造参数拿 `EmbeddingService`）⇒ 宿主**现在**想换向量化通道，
> 路径**仍然是**覆盖 §4 那个既有的 `EmbeddingService` Bean
> （`@Bean(destroyMethod="shutdown") @ConditionalOnMissingBean`），**完全不需要知道 V5 这两个新类的
> 存在**；`core` 侧也**没有**为它们加任何条件装配。端口存在的**唯一理由是语料**：E 段那 **34 例**
> 错误 / 取消 / 抽检路径要在 golden 里逐字复现「第 N 次调用抛错 / 第 M 次调用后取消 / `stats` 的
> 键序」，只有假实现能做到（生产实现会真打模型）。⚠ **端口面刻意与 `embed.js` 的真实调用面
> 一一对应、一个不多**（`embeddingStatus()` / `embedTexts(texts, cache, stats)` /
> `verifyEmbeddingConsistency(text, vector)`）：**取消不是端口方法**，它是
> `VectorQaEmbed.Request` 上的 `BooleanSupplier shouldCancel` 入参（`null` 等价于 JS 的
> 「传了个非函数」⇒ 永不取消）；`enabled` 也不是独立方法，从 `embeddingStatus()` 的返回体里读。
> 真正把它注册成 Bean（连同 V6 的 `VectorQaWorkerLauncher`）是 **V7b** 的事 ⇒ 届时本节与 §4 的表
> 会一起改。
> ⚠ **`statusCode` 只在同步路径可观测**：五个错误码**全是既有的** `VECTOR_QA_*`
> （**V5 零新增错误码** ⇒ HTTP 契约面一个字节没变），实测 `EMBEDDING_DISABLED` **400** /
> `CANCELLED` **409** / `EMBED_FAILED` **500** / `DIM_MISMATCH` **400** / `CACHE_INCONSISTENT` **500**。
> ⚠ 其中 `DIM_MISMATCH` 原先在 `02-api-contract.md` §7.3 被归到 **500** 档，V5 **据实改成 400**：
> Node 侧**四个**抛出点（`embed.js:87` / `:116` / `:129` + `routes/vector-qa.js:859`）
> **一个都没传第三个实参** ⇒ 全部落 JS 的默认参数 `statusCode = 400`。宿主做错误映射请以
> `02-api-contract.md` §7.3 那张**实测**表为准，别再用推断值。
> ⚠ **异步 job 路径根本看不见 `statusCode`**：`routes/vector-qa.js:405–417` / `:436–439` 的错误
> 被 route 的 `catch` 吃掉、只把 `{code, message}` 写进**任务记录**（`t.error` +
> `t.embedding.consistency = e.consistency || null`；测试集那条更简，只有 `s.error` / `s.errorCode`、
> **没有 `consistency`**）⇒ 只有**同步路径**（上传测试集的两个守卫 `:858` / `:859`）才走
> `fail` → `sendError` 按 `statusCode` 定 HTTP 码。宿主若在网关层按 HTTP 码统计向量化失败率，
> **异步任务的那部分一个都统计不到**。
> ⚠ **另一条宿主接自己缓存时会踩的口径**：`VectorQaEmbed` 固定 `cache='read'`
> （命中共享缓存直接用、新向量只落任务目录、删任务即彻底删除，`05-vector-qa-migration-plan.md`
> §5.3）；断点续算的复用判据是 `segmentHash`（**模型 + 段内文本**，分隔符 NUL / SOH）
> **而不是段序号** ⇒ 换模型或改任何一条文本都会让那一段重算。命中还要求**五项连乘**
> （文件读得出来 + `hash` 相同 + `model` 相同 + `vectors` 是数组 + 长度等于段长），
> 任何一项假都**重取并原地覆盖**那个 `embed-partial/seg-XXXX.json`。
> ⚠ **`verifyEmbeddingConsistency` 不读不写缓存**（`tools/embedding-service.js:290–307`）
> ⇒ 每抽检一条就**多发一个真实请求**。宿主若把向量化接到计费网关，请把这部分算进 QPS 与配额；
> 它的四条出口**恒含** `similarity` / `rounded` 两个键（E5 那 **14 例**钉的就是这个），
> `consistency.reason` 走 JS 真值（`v.reason || null`）⇒ `0` / `''` / `false` / `null` / 缺席
> **五种**都落成 `null`，别拿它当「失败原因枚举」用。
> E 段 **79 例** golden 0 diff（E0 导出面与常量 **5** / E2 `embedAll` 正常路径 **8** /
> E3 断点续跑 **18** / E4 错误与取消 **17** / E5 缓存一致性抽检 **14** / E6 `embedQueries` **17**）
> + **28 条**机械抽取源码串 + **2 条** Java-only 断言三重钉住；反向验证
> **118 处 → 106 RED + 6 条可证明等价（ⓒ）+ 3 条不可达的防御分支（ⓓ）+ 3 处「变异面已消除」**
> （累计 **680 → 798 处**，「跑绿先怀疑夹具」累计 **119 → 125**）
> （结论见 `03-parity-testing.md` §3.37、台账 **#260–#262**）。
> **V6 是 Phase 4 第一个真正新增 Bean 与 SPI 的批次**——`worker.js`（**105 行**）整文件清零，
> core 侧落 `VectorQaWorker`（**321 行**，`main(dir, runId)` 的全部业务）+ `VectorQaWorkerMain`
> （**273 行**，可执行 `main`：`argv` 解析 / 三个退出码 **0 / 1 / 2** / `failed` 终态兜底 /
> 父死子亡看门狗），server 侧落 `server/spi/VectorQaWorkerLauncher`（**95 行**）+
> `server/adapter/ForkedJvmVectorQaWorker`（**371 行**，缺省实现）+
> `server/adapter/InProcessVectorQaWorker`（**109 行**）
> ⇒ **`@Bean` 装配总数 19 → 20、Bean 覆盖点 17 → 18**（§4 的表新增一行
> `vectorQaWorkerLauncher`；已 grep 复核 `GraphBuilderServerConfiguration` 的 `@Bean` 实测 **20**、
> server 侧 **43** 个测试类 / **366** 例）。⚠ **仍然零新增依赖、零改 `pom.xml`**，
> 也**不必切 `<layout>ZIP</layout>`**——`PropertiesLauncher.class` 已随默认 `JarLauncher` 布局
> 打进 fat jar（V6 复跑实测 **46162963 字节 ≈ 44 MB** / `BOOT-INF/lib` **49** 个嵌套 jar）。
> ⚠ **宿主现在就可以覆盖它**：声明一个自己的 `VectorQaWorkerLauncher` Bean 即可整体换掉
> 「怎么起计算进程」这件事（比如换成 K8s Job / 平台自己的作业调度器），缺省给
> `ForkedJvmVectorQaWorker`；想在**同一个 JVM 里**跑（测试、单机小语料、或宿主的容器不给 fork）
> 就用 `InProcessVectorQaWorker`——⚠ 它**没有被装配成缺省**，要用得自己声明。
> ⚠ **本节最该转告的三条**：① **子进程的环境走白名单**——`childEnvironment` 只透传
> `PATH` / `JAVA_HOME` / `LANG` **三个键**；Node 侧那份 `{...process.env, ...CLEARED_KEYS}`
> 需要**显式清空**的 8 个模型 Key（`QWEN_KEY` / `DEEPSEEK_KEY` / `KIMI_KEY` / `GLM_KEY` /
> `VOLCANO_KEY` / `SILICONFLOW_KEY` / `QWEN_EMBEDDING_API_KEY` / `LLM_KEY`）在 Java 这边
> **天然缺席**⇒「计算过程不调模型」是**结构性保证**而不是约定，宿主就算在父进程里配了模型 Key
> 也漏不进去（⚠ `CLEARED_KEYS` 因此是个**文档性常量**，由测试断言「一个都不在子进程环境里」）；② **stdout 现在是 IPC 通道**——
> 子进程每条消息写成**一行紧凑 JSON**（Java 没有 Node 的 IPC），所以子进程**绝不能往 stdout
> 写别的东西**；万一写了（某个库直接 `System.out.println`），那一行解析不成 JSON，
> launcher 把它**转进 stderr 缓冲**而不是静默丢掉（V7 的兜底文案要读 stderr 的最后一行）；
> ③ **取消 = `Process.destroy()`（SIGTERM）→ 等 `KILL_WAIT_MILLIS` 5 s → SIGKILL**，
> 而**父进程侧的 `addShutdownHook` 双保险刻意没装**——它归 **V7b** 的 `VectorQaJobRegistry`
> （hook 要知道「哪些运行还活着」，装在 launcher 里就得挂一张静态活表，泄漏 hook 又与登记处打架）。
> ⇒ **宿主若现在就重启服务，正在跑的作业会被 SIGTERM 打断、盘上停在 `status:"running"`**
> （V6 已实测：SIGTERM 的退出码是 **143**，运行记录停在 `running` 且 `pid` 键还在），
> 补终态是**父进程** `finalizeRun` 的事，V7b 接线后才有。
> ⚠ **后续（V7 → V8b）**：`finalizeRun` 那半 V7b 已接线，但**父进程侧的 hook V7 实测没做** ⇒
> 由 **V8b** 补上，且落点从 `VectorQaJobRegistry` 挪到 **`VectorQaMaintenance`**
> （hook 的**生命周期**跟着 Bean 的 `initMethod` / `destroyMethod` 走最省事，登记处只出
> `cancelAllInFlight()` 这个能力）⇒ 上面那句「宿主重启会留下 `running`」**现在不再成立**，
> 验证步骤见 §8.3 与 `../V9-host-runbook.md` §5。
> ⚠ **fat jar 判据要往 jar 里看一眼**：launcher 判「classpath 上那唯一一个 jar 是不是
> Spring Boot fat jar」时**不只看**「单个条目 + `.jar` 后缀」，还要**打开 jar 查
> `PropertiesLauncher.class` 条目**——否则 surefire 的 `surefirebooter*.jar` 也是「单个 jar」，
> 会拼出一条必然 `ClassNotFoundException` 的命令（IDE / `mvn test` 形态就废了）。
> ⚠ **两种形态都已实测**：fat jar（`-cp app.jar -Dloader.main=… PropertiesLauncher`，
> 且用 `env -i PATH=… JAVA_HOME=… LANG=C.UTF-8` **清空环境**跑通）与 exploded classes
> （朴素 `-cp graph-builder-core/target/classes:<jackson 三个 jar>`）；
> ⚠ **`mvn spring-boot:run` 形态的冒烟没跑**（要起真 web 上下文并绑端口，本机沙箱禁），
> 宿主机复现命令见 §8。
> ⚠ **配置口 `graph-builder.vector-qa.worker.jvm-args` 这一批没做**（`GraphBuilderProperties`
> 目前**没有 vector-qa 段**）⇒ jvmArgs 走构造器缺省 `-Xshare:auto -XX:TieredStopAtLevel=1`
> （压启动时间：Spring 的 CDS 归档 + 只跑 C1 编译）；要改**只能靠覆盖 Bean**，配置口延到 **V7**。
> ⚠ **V6 零新增错误码**（worker 抛的是普通 `Error` 而**不是** `VectorQaError`，
> 没有 `code` / `statusCode`；三句文案逐字照抄，连 CLI 那句
> `用法：node tools/vector-qa/worker.js <任务目录> <运行ID>` 都照抄——它是给人看的复现命令）
> ⇒ HTTP 契约面一个字节没变；**端点数仍 0**（`/api/vector-qa/**` 仍 404，V7a/V7b 才有）。
> M 段 **52 例** golden 0 diff + **32 条**机械抽取源码串（**32 条 / 105 行**，是二十二段里
> 密度最高的一段）+ **4 个** Java-only 方法三重钉住；反向验证
> **130 处 → **124 RED + 5 条可证明等价/不可达（4 ⓒ + 1 ⓓ）+ 1 条变异体自身编译不过**（第一轮 106 RED + 23 GREEN + 1 INVALID；23 条 GREEN 里 **18 条补断言后转红**，定向复跑 **`RED 18 / 18`**）**（累计 **798 → 928 处**）
> （结论见 `03-parity-testing.md` §3.38、台账 **#263–#266**）。
> **V7（= V7a + V7b 合并成一轮）已交付：`routes/vector-qa.js`（**998 行** = 855 代码 + 57 注释 + 86 空行）
> 整文件清零 ⇒ Phase 4 的 Node 侧一行不剩**。这是 Phase 4 **第一次真的开 HTTP 面**：
> `/api/vector-qa/**` 从 404 变成 **19 个端点全部实现**，`@Bean` 装配总数 **20 → 26**、
> Bean 覆盖点 **18 → 24**（§4 的表新增六行：`vectorQaStore` / `vectorQaEmbeddingPort` /
> `vectorQaJobRegistry` / `vectorQaService` / `vectorQaRouter` / `vectorQaMaintenance`，
> 六个都带 `@ConditionalOnMissingBean`），全工程端点 **52 → 71**。
> server 侧新增 **11 个类 / 3580 行**——`server/web/` 六个：`VectorQaRouter` **393** /
> `VectorQaQuery` **120** / `VectorQaController` **104**（Servlet 皮：`read` / `write` / `dispatch`
> 三面；⚠ **V8c 修注册路径后 119 行**）/ `VectorQaHttpResponse` **88** / `VectorQaRouteContext` **87** / `VectorQaHttpRequest` **38**；
> `server/service/` 五个：`VectorQaService` **1380** / `VectorQaJobRegistry` **1135** /
> `VectorQaRouteException` **89** / `VectorQaMaintenance` **86** / `VectorQaLogSink` **60**
> ——再加 core 侧 **1 个类** `VectorQaDetailRows`（**169 行**，⚠ V8 抽 `jsonValue` 包内 seam 后 **177 行**；14 张明细表的
> 「JSON 行 ↔ 具名 record」往返 + `display` 投影）⇒ **998 行 Node → 3757 行 Java ≈ 3.8×**
> （按 **855** 行纯代码算 ≈ **4.4×**，是 Phase 4 各批里**最低**的倍率——路由层没有数值口径要复刻）。
> V6 的三个类顺带各扩一点：`VectorQaWorkerLauncher` 95 → **148**（补 `Run` 面的 `awaitExited(millis)` /
> `exit()` / `terminate()` / `destroy()` / `cancel()`）/ `ForkedJvmVectorQaWorker` 371 → **416** /
> `InProcessVectorQaWorker` 109 → **131**（⚠ V8 修 `alive()` 竞态后 **139**；
> ⚠ `ForkedJvmVectorQaWorker` 又被 **V8b** +2 行注释 ⇒ **418**）。⚠ **零新增依赖、零改 `pom.xml`**。
> ⚠ **原计划的 `VectorQaBodyLimitFilter` 没做、也不该做**：20MB 上限必须留在
> `VectorQaRouteContext.body()` 里——Node 的 `parseBody` 是「**先累积再判长度**」
> （`bodyOver20MbIs413` 与 `bodyChunksAfterTooLargeAreIgnored` 两例钉的就是这个次序），
> 挪进 Servlet `Filter` 会变成「读之前就拒」⇒ 与 golden 分叉（另见 §5.4）。
> ⚠ **两条真 bug 是 V7 自己撞出来的**（都已修，V8 各留一条**反向**变异体钉住）：
> ① `intentScopeOf` 原先把 `excludedIds` **也剥掉了**（剥三个键），而 worker 的排除集
> 正是取自 `run.intent.excludedIds` ⇒ 剥掉等于让「排除非意图节点」**静默失效**、
> 质检结果照出但范围是错的；修成只剥 `valueCounts` / `distinctValues` 两个内部键
> （`V8-S14` 反向）；② `reconcileTask` 遍历运行摘要时一度写成 `!status.equals("queued")`，
> 而 `text(JsonNode)` 对**缺键 / null 值一律返回 `null`** ⇒ `task.json` 里有一条没写 `status`
> 的运行摘要就 **NPE**（Node 的 `r.status !== 'queued'` 对 `undefined` 是安全的）；
> 修回 `!eq(status, "queued")`（`V8-J05` 反向）。
> ✅ **父进程侧的 `addShutdownHook → SIGTERM → 5 s → SIGKILL` 已由批次 V8b 装上**
> （V6 那条注记说它归 V7b 的 `VectorQaJobRegistry`，**实测 V7 没做**，V8b 的最终落点是
> **`VectorQaMaintenance`**：`start()` 装 / `stop()` 摘 hook，取消动作走
> `VectorQaJobRegistry.cancelAllInFlight()`，86 → **178** 行 + 1135 → **1202** 行）
> ⇒ 宿主重启时**两条路都覆盖**：Spring 关上下文的 `destroyMethod` 那一路、
> 上下文没关成就退的 JVM hook 那一路，都会「SIGTERM → 等 `kill-wait-millis`（缺省 **5000**）
> → SIGKILL」把计算子进程收干净，排队的作业**立刻**落终态 `cancelled`
> ⇒ 盘上**不再**停在 `status:"running"`。⚠ 用 systemd 托管时 `TimeoutStopSec` 要
> **> 10 s**（SIGTERM 等 5 s + 升级 SIGKILL 后再等 5 s；⚠ 两条队列都是**全局串行**的
> ⇒ 同时至多**一个**计算子进程，**不是** 5 s × N），建议 **60**；`kill -9` 打给父进程时 hook **不会跑**，
> 靠子进程自己轮询父 PID（1 s）退出（**2**）。**真机验证见本文 §8.3 与
> `../V9-host-runbook.md` §5**（反向验证 17 处的结论见 `03-parity-testing.md` §3.40）。
> ✅ **`OPTIONS` 那一发由批次 V8d 的 `VectorQaOptionsFilter` 答**（不是 controller）：
> `@Bean` 装配总数 **26 → 27**、Bean 覆盖点 **24 → 25**（vector-qa 的 **7 → 8**）——
> §4 的表新增 `vectorQaOptionsFilter` 一行，同样带 `@ConditionalOnMissingBean`、只依赖 `VectorQaRouter`。
> 它在**进 `DispatcherServlet` 之前**把 `OPTIONS /api/vector-qa/**` 交回 router，
> 状态码与三条 CORS 头**全部来自 router**（Filter 自己一个字面量都不抄）、**不读请求体**、
> **只拦这一条前缀**（org-graph 那 51 个端点没有 `OPTIONS` 短路 ⇒ 不替它们答）。
> ⚠ 为什么非得是个 `Filter`：方法级注解不写 method 列表时，spring-webmvc **6.1.14** 会把 `OPTIONS`
> 判成不匹配、交给 Spring 自己的 `HttpOptionsHandler`（**200 + `Allow`**，`dispatch` 不跑）；
> 写全 method 列表虽然能进 `dispatch`，`FrameworkServlet.doOptions` 又会**补一条** `Allow`
> ⇒ 两条路都违反「正好三条头」。`spring.mvc.dispatch-options-request` 缺省已是 `true`，**不是**它的锅。
> ⚠ **宿主若覆盖这个 Bean，`OPTIONS` 会退回 200 + `Allow`**（排查见 §5.3 与 §8.2 的第②步）；
> 反向验证 8 处的结论见 `03-parity-testing.md` **§3.42**、台账 **#279**。
> **V8 已交付（纯验证批，零新增主代码）**：反向验证 **92 处**变异体打 V7 落地的 **13 个源文件**
> （含夹具 `VectorQaRoutesGolden`），五个测试面分别打——`routes`（`VectorQaRoutesEndpointTest`）/
> `web`（`VectorQaControllerTest`）/ `launcher`（`VectorQaWorkerLauncherTest`）/
> `wiring`（`ServerConfigurationWiringTest`）/ `detail`（`VectorQaDetailRowsTest`）；
> 判定一律解析 `target/surefire-reports/*.xml`（`tests>0` 才算真跑到，否则记 `INVALID`）。
> 结论与每条 GREEN 的判据见 `03-parity-testing.md` **§3.39** 与 `05-vector-qa-migration-plan.md` §7.2。
> 验收物是 golden 的 **L 段 182 例**（只读半实测 **93** 例 / 写半 **89** 例）+ **C8 的 54 例对照表**
> （Node 侧 `tests/vector-qa-core.test.js` **40** 例 + `tests/vector-qa-routes.test.js` **14** 例
> 逐条指到 golden 的段与例名，`05` §7.4）。⚠ **HTTP 冒烟清单见本文 §8.2**（要在宿主机跑）。
> **2C-2c 是 Phase 2 唯一新增依赖的一批**——SSH 隧道要 `org.apache.sshd:sshd-core` 2.13.2
> （连带 `sshd-common` + `mina-core`，已 `<optional>` 声明并 exclude `jcl-over-slf4j`，§2）。
> Spring Boot、surefire、**POI 5.3.0 / PDFBox 3.0.3 / SSHD 2.13.2**（含全部传递依赖）均已在
> 本地 `~/.m2`，两个模块都走真实编译与真实依赖，早期那套「`javac` + 39 个 Spring stub +
> 自建 JUnit 启动器」的离线脚手架已废弃。
> **3D-3（`POST /extract` 路由本体）同样零新增依赖**：路由编排只用 Jackson + JDK NIO，
> 出网走既有 `HttpTransport`（`RoutedExtractorLlm` 当时是公网 / 内网 ccbNewClient 双通道，
> `MODEL_MODE=offline` 即自动切到信封协议——⚠ **那条内网信封通道已整体删除**，现状是
> 公网单通道 + 下面 §4 那几个 Bean 接缝），抽取引擎收在**新 SPI
> `ExtractEngineFactory`** 后面（默认实现 `GraphExtractorEngineFactory`，§4）。
> **这是 Phase 3 的里程碑**：`/api/org-graph/*` 的 51 个端点全部实现、**无条件 501 归零** ⇒
> 网关可以把整个前缀一次性切过来（§6.3）。
> **3E-1（`POST /api/graph-builder/tools/node-review`）把全工程最后一条无条件 501 也消掉了**，
> 同样**零新增依赖**：`NodeReview` 只用 Jackson，文案常量层 `NodeReviewText.java` 由
> `parity/emit-nodereview-text.py` **机器生成**，出网复用既有 `LlmClient` SPI，
> `@Bean` 装配总数仍 **19**（`NodeReviewService` 是 `@Service`、控制器是 `@RestController`，
> 都走组件扫描，不需要新装配点）。
> **3E-2（`POST /api/org-graph/audit-stream`）同样零新增依赖**，`@Bean` 总数仍
> **19**（`AuditStreamService` 是 `@Service`、`AuditStreamController` 是 `@RestController`）：
> SSE 只用 Servlet API（`getOutputStream()` 直写）+ Jackson，审核内核复用 3B-2 的
> `GraphAudit` / `PartitionedAudit`，出网复用既有 `LlmClient` SPI。⚠ 它带来**两条宿主可见的约束**：
> `BodyLimitFilter` 必须放行这条路径（上限与折算由控制器自己复刻，§5.4），
> 且网关侧要单独一条 `location` 并关掉 `proxy_buffering`（§6.3、§8 的 ⑩m）。
> **这批还修掉一条 3B-2 遗留的真实缺陷 #211**：`GraphAudit.deterministicAudit` 原先把
> 「真值但非数组」的 `nodes` / `edges` 折成空表（Node 是抛 `TypeError` 的）⇒
> `/audit-stream` 会推出一份看起来正常的确定性结果，而 Node 是 500。宿主若在自己的门禁里
> 复用 `graph-builder-core`，升级后这类畸形输入会**按 Node 语义抛
> `UnsupportedOperationException`**（不再静默成功）。
> 编译与实跑过程中修掉的问题见 `03-parity-testing.md` §7 的缺陷台账（#12、#26–#216）。
>
> **沙箱限制（对集成方有影响）**：验证环境禁止一切 socket 操作，`bind` 与 `connect` 都返回
> `Operation not permitted`。因此本工程的测试**不起任何本地监听端口**——`JdkHttpTransport`
> 的三处口径被拆成不开 socket 的包可见静态助手直接单测（`03-parity-testing.md` §3.11 的同源纪律），
> 2C-2c 的 SSH 隧道同理：「端口探测 + 建连 + 监听」三步全收在 `SshTunnelTransport` 后面，
> 对拍喂脚本化实现，一行真 socket 都不开（`03-parity-testing.md` §3.13）。宿主在正常环境里跑 `mvn -B test`
> 不受影响（`exchangeRejectsUnreachableHost` 从「沙箱拒绝」变成「连接被拒」，断言口径不变）。
> 例行验证请只用 `mvn -B test`。⚠ **`mvn -DskipTests package` 在离线机上会失败**，缺的**不是**
> 编译期依赖，而是 `spring-boot-maven-plugin:3.3.5` 的 **`repackage` goal 自己要拉的那套构件**：
> `spring-boot-loader-tools:3.3.5`、`spring-boot-buildpack-platform:3.3.5`、
> `maven-common-artifact-filters:3.3.2`、`plexus-build-api:0.0.7`、`micrometer-observation:1.12.11`、
> `maven-shade-plugin:3.5.0`、`plexus-utils:1.1`。缺件时**整个 package 阶段都失败**
> （连普通 jar 也出不来），而 `-Dspring-boot.repackage.skip=true` **救不了**——Maven 得先解析
> 插件才读得到这个参数。因此该插件被收进**默认激活**的 `boot-jar` profile：
> **`mvn -o -DskipTests -DskipBootJar package` 可以在纯离线环境下出普通 jar**（已实测 BUILD SUCCESS，
> core 907KB + server 278KB），宿主以 starter 方式集成时本来就只需要普通 jar；
> 要 fat jar 就联网跑一次 `mvn -DskipTests package`，或先把上面七个坐标拉进本地仓库。
> 默认行为（打 fat jar）与从前完全一致。
> ⚠ **后续更新（2026-11-11，已实测关闭）**：那七个构件现已全部在本地仓库 ⇒
 `mvn -B -o -DskipTests package` **完全离线也能出 fat jar**（BUILD SUCCESS，14.5 s，
 **46019817 字节 ≈ 44 MB**、`BOOT-INF/lib` **49** 个嵌套 jar、`Main-Class` 是
 `org.springframework.boot.loader.launch.JarLauncher`、`Start-Class` 是
 `com.graphbuilder.server.GraphBuilderApplication`，原 jar 留成 `…jar.original`）。
 `plexus-utils:1.1` **只有 POM 没有 jar**——这**不是缺件**，`repackage` 对它只解析 POM。
 ⇒ `-DskipBootJar` 从「缺件兜底」退回成「宿主只要普通 jar 时的更快出口」，
 Phase 4 的 V6（fork JVM）**不再有构建前置**。
> **宿主换新机器时才需要拉这七个坐标**（`mvn dependency:get -Dartifact=<GAV>` 逐个拉，
> 或直接联网跑一次 `mvn -DskipTests package` 让 Maven 自己拉）：
> `org.springframework.boot:spring-boot-loader-tools:3.3.5`、
> `org.springframework.boot:spring-boot-buildpack-platform:3.3.5`、
> `org.apache.maven.shared:maven-common-artifact-filters:3.3.2`、
> `org.sonatype.plexus:plexus-build-api:0.0.7`、
> `io.micrometer:micrometer-observation:1.12.11`、
> `org.apache.maven.plugins:maven-shade-plugin:3.5.0`、
> `org.codehaus.plexus:plexus-utils:1.1`（⚠ 最后这个**只有 POM**，`dependency:get` 会报
> 「找不到 jar」，属正常——`repackage` 只解析它的 POM）。
> ⚠ **另两条与形态选择直接相关的实测结论**：
> ① `<optional>true</optional>` 的 **POI 5.3.0 / PDFBox 3.0.3 / MINA SSHD 2.13.2 都进了
> `BOOT-INF/lib`** ⇒ **形态 A（独立进程）下 §4 那些条件性 501 走不到**，
> 「宿主需自行引入 POI」这条只对**形态 B（`@Import`）**成立；
> ② **`PropertiesLauncher.class` 随默认的 `JarLauncher` 布局一起打进了 fat jar** ⇒
> Phase 4 的 V6（fork JVM 跑 `VectorQaWorkerMain`）**不需要改 pom**、不必切 `<layout>ZIP</layout>`，
> 直接 `java -cp graph-builder-server-1.0.0.jar -Dloader.main=<主类> '
'org.springframework.boot.loader.launch.PropertiesLauncher <args…>` 即可；
> 已实测该命令能解析到 `BOOT-INF/classes` 与 `BOOT-INF/lib`
> （`--spring.main.web-application-type=none` 下 `Started GraphBuilderApplication in 2.365 seconds`）。
> ⚠ **§8 的 `curl` 冒烟清单必须在宿主机上跑**：本机沙箱禁止监听套接字，
> `java -jar` 会在 Tomcat `bind()` 处抛 `java.net.SocketException: Operation not permitted`
> （Spring 上下文本身完整初始化、`StartupReconciler` 自检日志正常 ⇒ 不是 jar 的问题）。
> ⚠ **一条环境相关的遗留（不是回归，但宿主上线前要收）**：`server.parity.NodeParityTest` 那
> **6** 例「Java 侧现场重算 + 与 Node 产物逐字比」的 **L2 双跑对拍**目前**整类自跳过**——
> 它 `@BeforeAll` 里的 `Assumptions.assumeTrue(resolveDataDir() != null)` 找的是**工作区外**的
> `/lqh/code/graph-builder/data`，那个目录已不存在。表现是 `Tests run: 0` 而 `Skipped` 仍是 **0**
> ⇒ **只看 `BUILD SUCCESS` 会误以为它跑了**（判定要解析 `target/surefire-reports/*.xml`
> 的 `tests` 属性，见本节上面那条 `-Dtest=A,B` 的转告）。同属环境依赖的还有
> 迁移工作区里 `parity/verify-goldens.sh` 的「**跳过 4**」条（⚠ **本仓没有 `parity/`** ⇒ 这一条在本仓不存在）。
> 两者都**不算回归**，恢复办法是把 Node 版仓库
> 放回工作区内、或用 `-Dgraphbuilder.parity.dataDir=<path>` 指过去 ⇒ 那 6 例自己回来，
> `server` 的用例数也会从 **657** 回到 **663**（`mvn -B test` 总数 **2010 → 2016**）。

## 4. Bean 覆盖点

全部带 `@ConditionalOnMissingBean`：宿主声明同类型 Bean 即可整体替换，不需要改本工程代码。

| Bean | 默认实现 | 什么时候要覆盖 |
| --- | --- | --- |
| `DataPaths` | 按 `graph-builder.data-dir` 拼路径 | 平台有自己的存储抽象（如对象存储 / 数据库）时，替换路径解析 |
| `AssetRegistryStore` | 读 `graph-assets-registry.json` + 模板库目录 | 资产注册表要收进平台的元数据库 |
| `AssetStore` | 文件存储 + per-asset `ReentrantLock` + 原子写 | 换持久化介质；或需要**跨进程锁**（多副本部署，见 §6.2） |
| `LlmClient` | **按配置二选一**：`graph-builder.llm.api-key` **非空** → `OpenAiCompatibleLlmClient`（properties 驱动的 OpenAI 兼容网关）；**为空** → `RoutedLlmClient`（env 驱动，公网 / 自定义网关两种模式一个入口，与 Node 的 `callLLMJson` 逐字对齐）。装配是 `@Bean @ConditionalOnMissingBean @Order(400)` | 平台已有统一模型网关；**离线 / 私有接口也走这一条**——注册同类型 Bean 即整体接管，内置默认让位，自己的 Bean 建议打 `@Order(100)`。⚠ 实现方必须给出**非 null 且 `apiKey` 非空**的伪 `LlmRoute`（五处「有没有模型」的门禁都读 `route() != null`），且**这个 Bean 覆盖不到 `POST /extract`**——那一面另注册 `GraphExtractor.LlmCall`（下面两行 + 本节末尾的告警块）。原内置 ccbNewClient 信封（`OfflineModel` / `OfflineConfigStore` 两个 Bean）已整体删除 |
| `EmbeddingClient`<br>（bean 名 `embeddingClient`） | `HttpEmbeddingClient`（百炼原生 `input.texts` 方言 + OpenAI compatible-mode），`@Bean @ConditionalOnMissingBean @Order(400)` | **离线 / 私有的向量化接口**：注册同类型 Bean 即整体替换。请求体就是 `EmbeddingService.buildBody` 的产物（`model` + `input` 裸数组或 `input.texts` 包装），返回体归一化成 `{"data":[{"index":i,"embedding":[…]}]}`（条数与顺序严格等于输入），于是缓存 / 分批 / 减半重试 / 进度回调**一行都不用改**；`向量化服务返回 <status>` 等四条前端依赖的失败文案由实现方产出 |
| `EmbeddingRoute`<br>（伪路由，**可空**） | **没有默认 Bean**：缺席即 null，`EmbeddingRoutes.resolve` 回落 SiliconFlow | 接离线向量化时**必须与上一行一起给**：`apiKey` 非空是「有没有向量模型」的判据（缺了 `embedTexts` 抛「未配置语义向量模型（QWEN_KEY）」），`model` 进磁盘缓存键（换模型 = 换缓存空间），`dim` 进 `embeddingStatus()` 与 Neo4j / HugeGraph 建索引，`apiStyle` 留 null 走 `data[].index` 方言，`batchSize` 按私有接口的批量上限填。`ObjectProvider` 收口，多个时按 `@Order` 取最小。⚠ 显式设 `INTENT_EMBEDDING_ROUTE` 仍压过伪路由 |
| `GraphExtractor.LlmCall`<br>（**可空**） | **没有默认 Bean**：缺席 ⇒ `GraphExtractorEngineFactory` 照旧 `new RoutedExtractorLlm(...)` 打公网 | **`POST /extract` 的出网层**，与 `LlmClient` 是**两个调用点**。只想换模型通道（分块 / 续跑 / 去重仍用内置 `GraphExtractor`）时注册它，比整体覆盖 `ExtractEngineFactory` 小得多；⚠ 必须与 `LlmClient` **同源**，否则两条链路分属两个通道。`ObjectProvider` 收口，多个时按 `@Order` 取最小 |
| `BodyLimitFilter` | 只拦 `/api/org-graph/`，1MB / 白名单 64MB。⚠ **一条放行例外**（批次 3E-2）：`POST /api/org-graph/audit-stream` 整条不拦，上限与折算由 `AuditStreamController.readBody` 自己复刻（64MB，且超限**折成空对象**而不是 413） | 平台在网关层统一限流，或想调整阈值。⚠ 换实现时要**一并复刻这条例外**，否则 SSE 端点的大图请求体会变成 413 + 标准壳（Node 那边是 200 + `{type:"error"}` 事件） |
| `RequestLogFilter` | `server/web/RequestLogFilter`（`OncePerRequestFilter`，`@Order(HIGHEST_PRECEDENCE)`，由 `GraphBuilderServerConfiguration` 装配）：签发 / 透传 `X-Request-Id`，每个请求记一条「请求完成」并按出口分流（5xx → `error 请求处理失败` 带 stack；4xx → `warn 请求返回错误状态`；超过 `slow-request-ms` → `warn 慢请求`；`/healthz`、`/api/health` 与非 `/api/` 路径 → `debug`） | 平台已有统一的访问日志 / 链路追踪（SkyWalking、Sleuth、自研 MDC 过滤器）。⚠ 覆盖后要**自己保证响应头里仍有 `X-Request-Id`**——前端 `web/src/utils/logger.ts` 与 `web/src/api/orgGraph.ts` 靠它把浏览器日志和后端日志串成一条链，也靠它给全局异常兜底行带上上下文 |
| `HttpTransport` | `JdkHttpTransport`（`java.net.http.HttpClient` 直连 REST），由 `GraphBuilderServerConfiguration` 以 `@Bean @ConditionalOnMissingBean` 装配 | 平台已有统一出站 HTTP（带 mTLS 的网关代理 / 自有客户端与连接池）；或需要给出站请求挂平台侧的链路追踪。**三条外呼链路全部走它**：Milvus 与 embedding 自批次 2C-2a，HugeGraph 自 **2C-2b-1**。宿主注册同名 Bean 即可整体替换，`core` 侧一行不改 |
| `XlsxWriter` | `SimpleXlsxWriter`（零依赖，纯 JDK） | 宿主已有 POI 且想统一用它产 xlsx；或需要样式 / 多工作表 / 公式（默认实现只写单表纯值） |
| `xlsxTextExtractor`<br>（`DocumentTextExtractor`） | `PoiXlsxTextExtractor`（Apache POI 当容器 + `SheetJsFormat` 渲染） | 平台有自己的表格解析服务；或宿主排除了 POI 又要打开 xlsx / xls 通道 |
| `docxTextExtractor`<br>（`DocumentTextExtractor`） | `PoiDocxTextExtractor`（DOM 遍历 `word/document.xml`，复刻 mammoth 的 raw-text 规则） | 同上（docx） |
| `pdfTextExtractor`<br>（`DocumentTextExtractor`） | `PdfBoxTextExtractor`（PDFBox 3 的 `Loader.loadPDF` + `PDFTextStripper`） | 同上（pdf） |
| `sshTunnelTransport`<br>（`SshTunnelTransport`） | `MinaSshTunnelTransport`（Apache MINA SSHD），由 `SshTunnelConfiguration` 以 `@ConditionalOnClass(SshClient.class)` 装配 | 平台已有统一的网络出口（VPC peering / 堡垒机代理 / mTLS 网关 / K8s port-forward）；或宿主排除了 SSHD 又要保留隧道能力。**按 Bean 名覆盖**（`@ConditionalOnMissingBean(name="sshTunnelTransport")`），因为「端口探测」与「建连」是同一个接口的两个方法，按类型判定会与宿主自己的 SSH 工具类互相干扰 |
| `DeployOrchestrator` | `GraphDeployer::deployGraph`（素材向量化一次 → 逐目标导入） | 部署要换成 MQ / 工作流引擎驱动的异步执行，或要在导入前后挂平台侧的审计与限流。**替换后进度事件流必须仍是 `{type:"embedding"\|"target", …}` 那一套**，否则 `DeployService` 的阶段状态机会停在中途（阶段计划 hugegraph **十阶段** / neo4j **九阶段**，见 `02-api-contract.md` §2.7.4）。⚠ 自上游 commit `2762ce2` 起接口有**两个重载**：2 参的 `deployGraph(job, onProgress)` 与 3 参的 `deployGraph(job, onProgress, refreshTargetUri)`。3 参那条是 **`default`** 方法（默认忽略钩子），既有实现不会编译失败；但**忽略钩子就等于回到旧 bug**——`DeployService` 靠它在**每个目标连接之前**重新 `ensure` SSH 隧道，不再沿用入口处那份地址快照。钩子类型是 `GraphDeployer.TargetUriRefresher`（单方法 `refresh(ObjectNode target)`，就地改 `target.url`） |
| `DocumentTextExtractors` | 用 `ObjectProvider` 收口上面三个 Bean | 一般不覆盖。一个都收不到时对应扩展名返回 501（见下） |
| `ExtractEngineFactory`<br>（批次 **3D-3**） | `GraphExtractorEngineFactory`（`new GraphExtractor(options, RoutedExtractorLlm)` → `extractor::extractFromDocsResumable`），由 `GraphBuilderServerConfiguration` 以 `@Bean @ConditionalOnMissingBean` 装配（插在 `llmClient` bean 之后） | 平台有**统一的抽取网关**（自建的分块 + 模型编排服务），想让 `POST /extract` 整体走它而不是本工程的 `GraphExtractor`。⚠ 覆盖后 §6.3 的**三条通道次序**（ID 直连 → 路径前缀降级 → LLM 分块）仍由 `ExtractService` 保持，被换掉的只有第三条通道里的引擎；详见本节末尾 |
| `workbookReader`<br>（`WorkbookReader`，批次 **V2b**） | `PoiWorkbookReader`（Apache POI 当容器 + `SheetJsGrid` 复刻 `sheet_to_json(header:1, defval:'')` 的**原始值**口径），由**独立的** `WorkbookReaderConfiguration` 以 `@ConditionalOnClass(XSSFWorkbook.class)` + `@ConditionalOnMissingBean(name = "workbookReader")` 装配 | 平台有自己的表格解析服务；或宿主排除了 POI 又要打开 vector-qa 的 `.xlsx` 上传通道。⚠ **不能拿 `xlsxTextExtractor` 的实现来顶**：那个给的是 `cell.w` **渲染值**（走 SSF），而 vector-qa 要 `cell.v` **原始值**（前端按 `typeof` 判「数值型 ID 可能已丢前导零」，日期还要保持序列号 `45306.33383101852`）。⚠ 覆盖时必须**同时**复刻 `!ref` 决定输出形状这条口径（含「单格 `<dimension ref="A1"/>` 不被采纳」，台账 **#232**），否则表头/行数会差一格 |

| `vectorQaWorkerLauncher`<br>（`VectorQaWorkerLauncher`，批次 **V6**） | `ForkedJvmVectorQaWorker`（fork 一个 JVM 跑 `com.graphbuilder.core.vectorqa.VectorQaWorkerMain`：fat jar 走 `-cp app.jar -Dloader.main=… org.springframework.boot.loader.launch.PropertiesLauncher`、exploded classes 走朴素 `-cp`；缺省 JVM 参数 `-Xshare:auto -XX:TieredStopAtLevel=1`；子进程环境**只透传白名单三键** `PATH` / `JAVA_HOME` / `LANG`；进度走 **stdout 的 JSON Lines**；取消 = SIGTERM → `KILL_WAIT_MILLIS` 5 s → SIGKILL；stderr 只留前 `STDERR_CAPTURE_CHARS` 4096 字符），由 `GraphBuilderServerConfiguration` 以 `@Bean @ConditionalOnMissingBean` 装配（插在 `serverBaselineReader` 之后） | 平台的作业调度器要接管「怎么起计算进程」（K8s Job / MQ 消费者 / 平台自有进程池）；或宿主的容器**不给 fork**（那就声明 `InProcessVectorQaWorker`，⚠ 它**没有**被装配成缺省）；或要改子进程的 JVM 参数（✅ **V7 已开配置口**：`graph-builder.vector-qa.worker.jvm-args` 与 `…worker.kill-wait-millis`，见 §7 ⇒ 这件事**不再需要**覆盖 Bean）。⚠ 覆盖时要自己保证两件事：**子进程环境不透传模型 Key**、**stdout 只走 JSON Lines** |
| `vectorQaStore`<br>（`VectorQaStore`，批次 **V7**） | 根目录 = `graph-builder.vector-qa.data-dir`，留空落 `<data-dir>/vector-qa/tasks`（`DataPaths.vectorQaTasksDir()`），对位 Node 的 `VECTOR_QA_DATA_DIR`；用**系统时钟与系统随机源**的那个构造器（golden 对拍另建钉死时钟的 store） | 任务目录要落对象存储 / 平台自己的持久层。⚠ 现在的 `renameWithRetry`、TTL 过期清理与 `task.json` 原子写全是**单进程本地文件系统**口径，多副本要连 §6.2 那把锁一起换 |
| `vectorQaEmbeddingPort`<br>（`VectorQaEmbeddingPort`，批次 **V7**） | `VectorQaEmbeddingAdapter`（薄适配到既有的 `EmbeddingService`） | 平台自带向量网关；或要把向量化的计费 / 限流 / 自有缓存挂在这一层。⚠ 换掉后 `VectorQaEmbed` 的分段与断点续跑仍按 `segmentHash(model, texts)` 认缓存 ⇒ 端口实现**必须对同一批文本逐次返回相同向量**，否则续跑会拿到不一致的分段 |
| `vectorQaJobRegistry`<br>（`VectorQaJobRegistry`，批次 **V7**） | 进程内的**两条全局串行队列**（向量化 / 计算子进程）+ 取消 + 删除 + 启动恢复 + 每小时 `prune` 的落点 | 作业要交给平台调度器（K8s Job / MQ 消费者）；或多副本要**跨进程**排队。⚠ `position`（**0 = 正在执行**、`n` = 队列第 n 位）与 `activity` 三面（`embedding` / `testsets` 摊平 `progress`、`runs` 把 `progress` 留成嵌套一键）都按「单进程双单并发」逐字对拍，换外部队列后这两个形状要自己复刻 |
| `vectorQaService`<br>（`VectorQaService`，批次 **V7**） | 19 个端点的**业务半**（1380 行）。`WorkbookReader` 用 `ObjectProvider` 收口：缺席时上传类端点回**条件性 501**，而不是启动就炸 | 平台要在端点前后挂自己的鉴权 / 审计 / 计量。⚠ 构造顺序必须 **store → registry → service**（`VectorQaService` 的几个静态助手反过来被登记处调用，但那是静态调用、不构成 Bean 环） |
| `vectorQaRouter`<br>（`VectorQaRouter`，批次 **V7**） | 19 条映射规则 + `matchRoute`（method 相同**且**段数相等，`:param` 段吃任意值）+ WHATWG 口径的最小 URL 解析 + `OPTIONS` 短路（**在匹配路由之前**就 204 + 三条 CORS 头）+ 成功/错误两种外壳 + `RAW` 哨兵 | 要把整张路由表挂到宿主自己的网关上。⚠ 换掉后这三样必须逐字保持：`Content-Type` 的**两个字面量**（JSON `application/json;charset=utf-8` **无空格** / CSV `text/csv; charset=utf-8` **有空格**）、`Content-Disposition` 的 RFC 5987 段、404 的 `VECTOR_QA_NOT_FOUND`「接口不存在」 |
| `vectorQaOptionsFilter`<br>（`VectorQaOptionsFilter`，批次 **V8d**） | `extends OncePerRequestFilter`：在**进 `DispatcherServlet` 之前**把 `OPTIONS /api/vector-qa/**` 交回 `vectorQaRouter`，答 **204 + 三条 CORS 头**（`shouldNotFilter` 双重把关：方法必须是 `OPTIONS`、路径必须在前缀下；不读请求体；router 说不管就 `chain.doFilter` 交回宿主）。状态码与头**全部来自 router**，Filter 自己不抄一份 | 平台自带统一 CORS / 预检网关，要由它答这一发。⚠ **覆盖之后 `OPTIONS` 会退回 Spring 的默认处理 = `200 + Allow: GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS` + `Accept-Patch:`**（不是 204、头也不止三条）⇒ 与 golden 分叉，且跨域前端会被浏览器挡住；真要覆盖就得由平台**逐字**答那三条头。回归钉 `VectorQaOptionsFilterTest`（9 例，§8.2 第②步） |
| `vectorQaMaintenance`<br>（`VectorQaMaintenance`，批次 **V7**，⚠ **V8b 起它还管父进程侧的关停保险**） | `@Bean(initMethod = "start", destroyMethod = "stop")`：启动时 `reconcileAll()` 一次（尾巴自带一发 `prune`），之后**每小时**只 `prune` 一次；对位 `startVectorQaMaintenance()`，Node 的 `pruneTimer.unref()` 在 Java 侧对位成**守护线程**。**V8b 起 `start()` 另外装一个 JVM shutdown hook**（线程名 `vector-qa-shutdown`、**显式非守护**），`stop()` **先取消在跑与排队的作业**（走 `VectorQaJobRegistry.cancelAllInFlight()`：SIGTERM → 等 `kill-wait-millis`（缺省 **5000**）→ SIGKILL）、**再**关定时器、**最后**摘 hook | 清理要交给平台的定时任务 ⇒ 声明一个空实现顶掉它，**别让它和平台任务双跑**（两侧都会删过期任务目录）。⚠ `start()` 是幂等的：前半每次都跑、定时器与 hook **各只装一次**。⚠ **顶掉它等于把关停保险一起顶掉**：空实现既不装 hook 也不取消作业 ⇒ 平台必须自己保证「关停前把计算子进程收干净」，否则宿主重启会留下**孤儿进程**与盘上的 `status:"running"`。⚠ systemd 托管时 `TimeoutStopSec` 要 **> 10 s**（SIGTERM 等 `kill-wait-millis` 5 s + 升级 SIGKILL 后再等 5 s；⚠ 两条队列都是**全局串行**的 ⇒ 同时至多**一个**计算子进程，**不是** 5 s × N），建议 **60**（留出 Spring 关上下文与 Tomcat 排空的余量），真机验证见 §8.3 与 `../V9-host-runbook.md` §5 |

**`DocumentTextExtractor` 自批次 2D-2 起有默认实现**，`/parse-document` 的二进制通道开箱可用。
覆盖点是 **Bean 名**（`xlsxTextExtractor` / `docxTextExtractor` / `pdfTextExtractor`），
不是类型——三个实现同属一个接口，按类型判定会互相干扰：

```java
// 顶掉 docx 的默认实现：名字必须一模一样
@Bean("docxTextExtractor")
public DocumentTextExtractor platformDocxExtractor(PlatformDocConverter converter) {
    return new DocumentTextExtractor() {
        @Override public boolean supports(String extension) { return "docx".equals(extension); }
        @Override public Extracted extract(byte[] content, String extension) {
            // 对齐口径见下三条；Node 侧取的是 mammoth.extractRawText(...).value || ''
            return Extracted.text(converter.toPlainText(content), "docx");
        }
    };
}
```

默认实现所在的两条配置都带 `@ConditionalOnClass`，因此**依赖缺席时整体退避**，服务照常启动：

| 配置类 | 条件 | 装配的 Bean |
| --- | --- | --- |
| `PoiDocumentExtractorConfiguration` | `@ConditionalOnClass(XSSFWorkbook.class)` | `xlsxTextExtractor` + `docxTextExtractor` |
| `PdfBoxDocumentExtractorConfiguration` | `@ConditionalOnClass(PDDocument.class)` | `pdfTextExtractor` |

宿主以 starter 方式 `@Import` 集成时，POI / PDFBox 是 `<optional>true</optional>` 的编译依赖、
**不会被传递过来**，需要自行引入（或注册同名 Bean 顶掉，此时根本不需要这两个库）：

```xml
<dependency><groupId>org.apache.poi</groupId><artifactId>poi-ooxml</artifactId><version>5.3.0</version></dependency>
<dependency><groupId>org.apache.pdfbox</groupId><artifactId>pdfbox</artifactId><version>3.0.3</version></dependency>
<!-- 若宿主的 BOM 把 commons-codec 压到 < 1.17.0，POI 5.3.0 会在运行期报 NoSuchMethodError（§2） -->
```

自己写实现时有三条对齐要求，否则响应会与 Node 版分叉（详见 `02-api-contract.md` §2.6）：

- `Extracted.format` 必须是 `"docx"` / `"pdf"` / `"xlsx"`（`xlsx` 与 `xls` **同一个值**），
  它参与「是否截断」的判定——`xlsx` / `xls` 永不截断；
- xlsx 通道要填 `sheets`，每项 `{name, headers, rows, data, dataTruncated}`：表头用
  「按列精确拆」而不是「按逗号切 CSV」（引号内逗号会切错），`rows` 是**全量**行数，
  `data` 最多 2000 行、单格最多 500 字符，截断时置 `dataTruncated:true`；
- 文本用 `Extracted.text(text, format)` 构造（`sheets` 为 `null`，响应里保留键）。

多个 Bean 会全部注入（`ObjectProvider` 收口），按 `supports(extension)` 选第一个命中的；
一个都没有时 `find()` 返回 `null`，`DocumentParseService` 抛 501 `ORG_GRAPH_NOT_PORTED`，
消息里点名扩展名。**这是刻意设计**：自己写 docx/pdf 解码会与 `mammoth` / `pdf-parse`
产出「结构对但内容 subtly 错」的结果，比 501 难查得多——批次 2D-2 正是因为发现
POI 的 `DataFormatter` 与 SheetJS 有 **40.37% 的格子对不上**，才改成把 SSF 引擎整体移植
（`03-parity-testing.md` §3.9 与 §7 #70）。这条退避路径与三个 Bean 名都由
`DocumentExtractorConfigurationTest`（5 例，用 `FilteredClassLoader` 真模拟「类不存在」）守护，
改名或改条件会当场红。

> ⚠ **pdf 通道与 Node 存在刻意登记的偏离**：Node 侧 `pdf-parse` 已升到 2.x（导出对象而非函数）
> 而路由仍按 1.x 调用，任何 pdf 都恒 500。Java 侧按设计意图正常返回 200。
> 灰度或做端到端 diff 时不要把「Node 500 / Java 200」当成回归
> （`03-parity-testing.md` §7 #69，Node 侧修法也记在那里）。

**接模型有两条内置路径 + 一条 SPI 路径**，按优先级从上往下：

| # | 怎么配 | 走哪个实现 | 适用 |
| --- | --- | --- | --- |
| ① | `graph-builder.llm.api-key`（或 `LLM_KEY` + `LLM_BASE_URL`）非空 | `OpenAiCompatibleLlmClient` | 平台已有统一模型网关，想用 Spring 配置直接钉死路由，不读环境变量 |
| ② | 什么都不配，只给 `DEEPSEEK_KEY` / `QWEN_KEY` / `KIMI_KEY` / `GLM_KEY` / `VOLCANO_KEY` / `SILICONFLOW_KEY` / `LLM_MODEL`+`LLM_ENDPOINT`+`LLM_KEY` | `RoutedLlmClient`（公网 / 自定义网关） | **默认路径**，与 Node 版逐字对齐。四级优先级：自定义网关（`LLM_MODEL` 命中且该条有 key）→ `deepseek-chat` → `qwen-plus` → 全缺则调用时 503 |
| ③ | 离线 / 私有接口：注册自己的 `LlmClient` Bean（chat）+ `EmbeddingClient` + `EmbeddingRoute` 伪路由（向量化）+ `GraphExtractor.LlmCall`（`/extract`），四个都是 §4 的覆盖点，`@Order` 建议 **100** | 宿主 / 对接团队的实现类，一个 jar 里给齐即可 | 内网部署。原「只给 `MODEL_MODE=offline` 就开箱可用」的内置 ccbNewClient 信封已整体删除，不再有自带私有协议这条路。⚠ **只覆盖 `LlmClient` 覆盖不到 `POST /extract`**（P2，见本节末尾的告警块）：四个接缝要一起给，否则表现为「只有建图失败、其它模型接口正常」 |

①② 两条内置路径的对外契约都是 `LlmClient`，3B–3E 的端点层不感知差别；③ 的四个接缝逐个列在 §4 那张覆盖点表里。
**一个密钥都没配也不会起不来**：路由照样注册（只是 `key` 全为 null），服务正常启动，
AI 辅助功能在**调用时**返回明确的 503 `LLM_UNAVAILABLE`（`未配置 LLM API Key`），
模板校验、草稿管理、发布、部署等能力不受影响。

覆盖 `LlmClient` 的最小实现：

```java
@Bean
@Order(100)   // 内置默认是 400；单 Bean 口径的让位靠 @ConditionalOnMissingBean，@Order 只在集合口径下决定胜负
public LlmClient platformLlmClient(PlatformModelGateway gateway) {
    return new LlmClient() {
        @Override public boolean available() { return gateway.enabled(); }
        // 离线部署给一条伪路由：host/path 用不上，apiKey 必须非空（它是「有没有模型」的总门禁）
        @Override public LlmRoute route() {
            return new LlmRoute("offline", "/spi", "offline", gateway.model(), "gateway");
        }
        @Override public String chat(String prompt, String system, Options options) {
            return gateway.complete(system, prompt, options.maxTokens(), options.temperature());
        }
    };
}
```

⚠ `route()` 返回 `null` 只对 `/enhance/proposals` 是**优雅降级**（`E01` 记 `deferred`、`E06` 退化人工，
见下面）；其余门禁（`GraphToolsService` / `DocumentParseService` /
`QualityPipelineService` / `ExtractService`）会直接 503 `LLM_UNAVAILABLE`（`未配置 LLM API Key`），
`/audit-stream` 则**静默 fail-open**（确定性规则照跑、语义层整段跳过，只推一个 `warning` 事件）。所以离线部署一律给伪路由。

`LlmClient.Options` 的默认值与 Node 侧一致（`temperature=0.2`、`maxTokens=8192`、超时 5 分钟）——
结构化 JSON 输出要低温，超时放宽是因为大批量生成可达 2-4 分钟。覆盖实现时请保持这组默认值，
否则质检的 LLM 追加项（`R01`–`R04`）行为会与 Node 版分叉。

自 Phase 2 批次 2A 起，`/quality/scan` 的语义层**真的会调用** `LlmClient`（此前 `semantic` 恒为
`null`，这个 Bean 实际上是死代码）。调用口径与 Node 的 `callLLMJson(prompt, SYSTEM,
{maxTokens: 4096})` 逐字段对齐：`QualitySemantic` 传 `new LlmClient.Options(4096, 0, 0)`，
其中 `0` 表示「取默认」——`temperatureOr` / `timeoutOr` 会回落到 `0.2` 与 5 分钟。
覆盖实现时若把 `Options` 里的 0 当成字面量温度，四条语义规则会拿到与 Node 不同的采样参数。

自 Phase 2 批次 2B-1 起，`/enhance/proposals` 的两条增强任务（`E01` 召回素材对齐、`E06` 别名
优化）也用同一个 `LlmClient`，口径是 Node 的 `callLLMJson(prompt, OPTIMIZER_SYSTEM,
{maxTokens: 12000})`，即 `new LlmClient.Options(12000, 0, 0)`——提议要吐整棵子树，额度比默认的
8192 大。`route()` 返回 `null` 时该端点**不算错误**：`E01` 记 `deferred`、`E06` 退化为人工提议，
响应里 `llm` 为 `{available:false, calls:0, failed:0}`，其余提议全部来自确定性规则。

批次 2B-2 的 `/reviews/apply` 反而**不调用** `LlmClient`：它的复检直接调 `QualityScan.scan`
（确定性那 6 条规则），语义层在 Node 侧是由路由在缓存之外追加的，apply 链路里没有这一步。
所以 apply 的行为与宿主模型完全无关，可以在不接网关的环境里端到端验证。

两条与宿主相关的行为：

- `route()` 返回 `null` 时，四条语义规则整体降级为 `skipped`（`error: "LLM_UNAVAILABLE"`），
  响应里的 `semantic.llmAvailable` 为 `false`，端点仍 200——**不是**错误；
- 语义结果按 `quality/llm-cache/<ruleId>-<digest>.json` 落盘缓存（`digest` 由判定项算出，
  与模型无关），因此同一份源表重复扫描不会再调模型。宿主若换了模型，需要清这个目录。

批次 2D-1 的 `/document-triage` 也调 `LlmClient`，口径是 Node 的
`callLLMJson(prompt, RELEVANCE_SYSTEM, {maxTokens: 300})`，即
`new LlmClient.Options(300, 0, 0)`。它是**成本敏感**的一处：分诊要在用户上传文档后
秒级返回，所以额度只有 300（其它端点是 4096 / 12000）。`route()` 返回 `null`、调用抛异常、
或画像已经 doomed（过短 / 乱码率超阈值）时**一次都不调**，端点仍 200——
`relevance` 退化为 fail-open（按「相关」处理），不会因为网关抖动把用户的语料判死。

批次 3B-1 的 `/fill-gaps` 也调 `LlmClient`，口径是 Node 的 `callLLMJson(prompt, system)`
——**不传第三个参数**，于是 maxTokens / temperature / timeout 全走默认值
（`LlmClient.Options.defaults()`：8192 / 0.2 / 300s）。它与上面两处**刻意不同**的一点是
**不 fail-open**：`route()` 返回 `null` 时直接 **503** `ORG_GRAPH_LLM_UNAVAILABLE`，
模型调用抛错时**原样向上传播**。理由是填充是写路径（结果会被前端塞回草稿），
静默降级会让用户以为补全成功了。⚠ 因此 503 **不是** 501，网关「按 501 回退 Node」的兜底
对它不生效（§6.3）。另一个端点 `/resolve-entities` **压根不碰模型**，零出网、可离线验证。

批次 3E-2 的 `AuditStreamService` 也构造注入 `LlmClient`，`GraphAudit` 内部的调用口径与
`/fill-gaps` **完全相同**（Node 的 `callLLMJson(prompt, system)`，不传第三个参数 ⇒
8192 / 0.2 / 300s），但**失败语义是 fail-open**：`route()` 返回 `null` 或调用抛错时，
SSE 流仍照常推送确定性发现与 `done` 帧，只把原因写进内核的 `llm` 字段并推一个
`{type:"warning"}` 事件。理由是质检只读、规则发现（`deterministic`）必须交出去；
填充是写路径，静默降级会让用户以为补全成功了。

**成本口径要单独算**：`nodes > 1000 || edges > 1000` 时审核走分治，
模型调用次数 = `批次数 + 1`（各批一次 + 跨批一致性汇总一次），并发度 `auditConcurrency = 4`
（同一时刻最多 4 个在途请求），每层最多 `retries = 2`（3 次尝试，退避 `1200ms → 2400ms`）。
模型全挂时一次请求会留下 `(批次数 + 1) × 3` 条调用记录——**这条计数也是对拍契约的一部分**
（Java 侧刻意**不预判路由**，否则计数会从 6 掉到 0，见 `03-parity-testing.md` §7 #157）。

`server` 模块里其余组件（`OrgGraphService` / `QualityPipelineService` / `DocumentParseService` /
`DeployService` / **`GraphToolsService`（批次 3B-1）** / **`AuditStreamService`（批次 3E-2）** /
**`ExtractService`（批次 3D-1a）** /
`StartupReconciler` / 控制器 /
`GlobalExceptionHandler`）由 `@ComponentScan` 注册，不带条件注解。要整体关掉某一层，
用 `@ComponentScan.Filter` 或在宿主里排除该配置类。
⚠ `GraphToolsService` 与 `AuditStreamService` 都构造注入 `LlmClient`，
而 `LlmClient` 是 `@Bean @ConditionalOnMissingBean` 的：宿主若把这个 Bean 整体排掉（而不是覆盖），
`/fill-gaps`、`/resolve-entities` 与 `/audit-stream` 会因 `UnsatisfiedDependencyException`
**启动失败**。要「不接模型」请注入一个 `route()` 返回 `null` 的实现，而不是不提供 Bean。
⚠ 两者对「没有路由」的反应不同：`/fill-gaps` 503、`/audit-stream` 推 `warning` 事件。
⚠ **`ExtractService`（批次 3D-1a）只构造注入 `DataPaths`**，
**零模型调用** ⇒ 「不接模型」的部署里 `/extract-progress` 照常可用。
它有两个构造器：`@Autowired` 的 `(DataPaths)` 生产版，与 `(ExtractCacheStore, ExtractProgressRegistry)`
的测试版（两处时钟都可钉）。⚠ **`ExtractCacheStore` 与 `ExtractProgressRegistry` 都不是 Bean**
（普通类，由 `ExtractService` 自己 new）——这是**刻意的**：Node 侧那两个也是模块级单例，
做成 Bean 会诱导宿主注入第二个实例，而**进度表必须与写入方是同一个对象**
（3D-3 的 `POST /extract` 会往同一张表里写）。宿主若要换成 Redis 之类的共享存储，
覆盖 `ExtractService` 整个 Bean 比覆盖注册表更安全。

**批次 2C-1 新增的三个部署组件**（`DeployTargets` 自 2C-2c 起也升为 Bean）：

| 组件 | 是不是 Bean | 说明 |
| --- | --- | --- |
| `DeployService` | ✅ `@Service` | 部署四个端点的门面（`deployTargetsInfo` / `deployProgress` / `deployPreview` / `deployGraph` + `runDeployJob`）。构造器有三个：`@Autowired` 的 7 参生产装配、`(DeployTargets, DeployProgressRegistry)` 的只读最小装配（2C-1 那两个端点的测试用）、11 参全量装配（注入时钟 / 随机数 / 作业 `Executor` 供对拍）。**时钟与随机数都是注入的**：`deployId` 由 `Date.now().toString(36)` + `Math.random().toString(36)` 拼成，生产装配是 `System::currentTimeMillis` 与 `Math::random` |
| `DeployTargets` | ✅ `@Bean @ConditionalOnMissingBean`（2C-2c 起） | 纯配置投影，无状态、无 IO。它只读 `GraphBuilderProperties.Deploy`，所以宿主想改目标解析口径，**改配置**而不是覆盖 Bean；升为 Bean 是为了让部署链路其余组件（`SshTunnels` / `ServerBaselineReader`）共享同一份解析结果 |
| `DeployProgressRegistry` | ❌ **刻意不是 Bean** | 生命周期跟着进程走，由 `DeployService` 持有。它是**进程内存**里的进度表（Node 侧同样是模块级 `Map`），多副本部署时必须由网关按 `deployId` 粘性路由；宿主要换成 Redis / 数据库，替换点在 `DeployService` 而不是这个类 |

> **SSH 隧道自批次 2C-2c 起照 `DocumentTextExtractor` 的模式做成 SPI + 条件装配**
> （`SshTunnelConfiguration`：`@ConditionalOnClass(SshClient.class)` + `@ConditionalOnMissingBean(name="sshTunnelTransport")`）。
> 宿主若已有统一的网络出口方案（跳板机 / service mesh / K8s port-forward），注册同名 Bean 即可，
> 不需要引入 `sshd-core`。`SshTunnels` 用 `ObjectProvider` 收口传输层，**零候选时服务照常启动**：
> 只有配了直连 URL（`NEO4J_DEPLOY_URL` / `HUGEGRAPH_DEPLOY_URL` / `MILVUS_URL`）的目标可用，
> 只配 `*_SSH_HOST` 的目标在部署时报 502 `ORG_GRAPH_DEPLOY_*_TUNNEL_FAILED`
> （三份 `readConfig()` 的错误文案已逐字记录在 `03-parity-testing.md` §3.10）。
> SPI 只负责「能不能连上」——`isPortOpen(int)` / `connect(SshTunnelSpec)` / `Session.listen(int,String)`
> / `Session.isListening()` 四个方法刻意贴着 Node 的 socket 操作切；「直连优先 → 单例复用**前先校验
> 监听存活** → 端口已被占用则复用 → 建连 → 监听失败视为已有隧道」这套状态机留在 `SshTunnels` 里
> 逐字对拍（§3.13 的 A 段，50 组输入）。
> `Session.close()` 必须**幂等且不抛异常**（对应 Node 的 `destroyTunnel` 把 `server.close()` 与
> `client.end()` 都 try/catch 吞掉），自己写实现时别漏。
>
> ⚠ **两条自上游 commit `2762ce2` 起的硬契约**（实现方最容易踩）：
> ① `Session.listen` 只有在**端口已被占用**时才抛 `java.net.BindException`，其余监听失败
> （端口被系统保留 / 无权限 / 地址不可用）必须原样上抛——`SshTunnels` 只对 `BindException`
> 走「视为已有隧道、直接复用该端口」的回落分支，一律当成端口被占会返回一个**没人监听**的地址，
> 把配置错误伪装成部署期的 `ECONNREFUSED`。
> ② `Session.isListening()` 必须在「SSH 被静默断开 / 本地监听已关」之后返回 `false`，
> `SshTunnels.ensure` 靠它决定复用单例还是销毁重建（Node 侧读的是 `tunnel.server.listening`）。
> 默认实现返回 `true`，是给 VPC peering / 堡垒机代理这类**没有本地监听**的宿主方案留的；
> 有本地监听的实现若沿用默认值，失效隧道会被一直复用，症状是「部署莫名失败、日志只有一条连接被拒」。
> `SshTunnelSpec` 同期加了 `keepaliveCountMax`（与 `keepaliveIntervalMillis` 相乘 = 多久没响应算断开）：
> neo4j 通道是 **10s × 10（≈100s）**，hugegraph / milvus 沿用 `ssh2` 默认的 **15s × 3**；
> 底层库不支持该语义时可以忽略这个字段，但那时 `isListening()` 就必须自己判活。

**批次 2C-2a 新增的向量库与向量化组件**（`VectorStores` 与 `EmbeddingService` 自 2C-2c 起是 Bean）：

| 组件 | 是不是 Bean | 说明 |
| --- | --- | --- |
| `core/vector/VectorStores` | ✅ `@Bean @ConditionalOnMissingBean`（2C-2c 起） | **实例级**注册表（Node 侧是模块级全局），构造器要 `HttpTransport` + env（+ 可选假时钟/假 sleeper）。宿主接自己的向量库有两条路：覆盖整个 Bean，或注入这个 Bean 后调 `registerVectorStore(id, impl)`（**可遮蔽内建 id**） |
| `core/vector/MilvusStore` / `Neo4jNativeVectorStore` | ❌ 由 `VectorStores` 的工厂产出 | 两个内建 provider（`milvus` / `neo4j-native`），不单独暴露 |
| `core/embedding/EmbeddingService` | ✅ `@Bean(destroyMethod="shutdown") @ConditionalOnMissingBean`（2C-2c 起） | 构造器要 `EmbeddingClient` + 缓存目录 + env + **可空的伪路由**（装配侧用 `ObjectProvider` 收口，缺席即 null）。磁盘缓存是「攒批 + 2s 定时 flush」，`shutdown()`（等价 Node 的 `flushDiskCache`）由 **`destroyMethod`** 在容器关闭时调用——宿主若覆盖这个 Bean，请自己保证 `shutdown()` 仍被触发，否则最后一批缓存会丢 |
| `core/embedding/HttpEmbeddingClient` | ✅ `@Bean @ConditionalOnMissingBean @Order(400)`，bean 名 **`embeddingClient`**（原由 `EmbeddingService` 内部 `new`） | 刻意放在 **`core`** 而不是 `server`：它只依赖 `HttpTransport`，放 core 才能让「请求 URL / header / body」这组可观测产物直接被 golden 对拍覆盖。**它是 `EmbeddingClient` 的内置默认实现**——原按 `provider==offline` 分流的 `OfflineEmbeddingClient` 装饰器已随内网信封模块删除；离线 / 私有的 embedding 接口就注册同类型 Bean 顶掉它（契约见 §4 覆盖点表那行） |

> 2C-2a 交付时这四条**都还不是 Bean**（两个消费端点仍是 501，注册了也只是空转对象）。
> 2C-2c 落地编排层时按「**宿主有没有替换需求**」这条判据重新过了一遍：
> `VectorStores`（宿主可能接自己的向量库）与 `EmbeddingService`（宿主可能接自己的模型网关，
> 且带 `shutdown()` 生命周期）**升为 Bean**；`MilvusStore` / `Neo4jNativeVectorStore` 与
> `HttpEmbeddingClient` 仍由工厂内部 `new`——它们没有独立的可替换语义，替换点分别是
> `registerVectorStore(id, impl)` 与 `EmbeddingClient`。
> `DeployProgressRegistry` 维持**不是 Bean**（判据同上：替换它等价于替换 `DeployService` 的装配）。

**批次 2C-2b-1 / 2C-2b-2a / 2C-2b-2b 新增的图后端协议层与主体**（`GraphBackends` 自 2C-2c 起是 Bean，其余仍不是）：

| 组件 | 是不是 Bean | 说明 |
| --- | --- | --- |
| `core/backend/HugeGraphClient` | ❌ 由后端 `new`（`HugeGraphBackend.clientForTarget`，2C-2b-2a 已落地） | 构造要 `url` / `graph` / `graphspace` / `user` / `password` / `apiStyle` / `timeoutMs` / `retries` / `maxBatch` + **注入的 `HttpTransport`**，全部来自部署目标（`GraphBuilderProperties.Deploy.HugeGraph` 或 env；`maxBatch` 无配置键，取 core 常量 `MAX_BATCH`），不是进程级单例。宿主想换传输实现，覆盖点是 `HttpTransport` Bean（见本节开头那张表），不是这个类 |
| `core/backend/HugeGraphSchema` | ❌ 全静态工具类 | 私有构造，只有静态方法与常量（`SCHEMA` / `LABEL_KINDS` / `planSchema` / `ensureSchema` / `inspectGraph` / `resetGraph`）。没有可替换的状态，做成 Bean 没有意义 |
| `core/backend/{GraphBackend,DeployRequest,DeployProgress,BatchProgress}` | — 契约面 | 接口与不可变参数包，不是组件。`DeployRequest` 在 2C-2b-2a 补齐 `mode` / `diff` / `clean` / `storeEmbedding` / `template` / `client` 六个键（`clean` 与 `storeEmbedding` 保持 `JsonNode`，因为 Node 的判据是 `!== false` 与 `=== true` 这种**严格布尔**比较；`client` 承接 Node 的 `target.client`——活对象塞不进 `JsonNode`） |
| `core/backend/HugeGraphBackend` | ❌ 由 `GraphBackends` 的内建工厂 `new` | 构造要 `HttpTransport` + env 视图 + 时钟/sleeper + 可选 `EmbeddingService`。**每次 `resolveBackend` 都新建**（Node 的两个工厂同样如此）：后端对象带传输与时钟依赖，跨部署复用会让一次部署的进度回调漏到下一次 |
| `core/backend/Neo4jBackend` | ❌ 同上 | **批次 2C-2b-2b 起写入主体完整可用**：11 条 Cypher 常量 + `RELATION_LABELS` 白名单 + `relationCypherForType` / `treeCypherForType` 两个工厂 + `deployDocument` 全路径 + `readGraphState` / `readPaged` / `preClean` / `deleteByCypherIds` / `ensureIdIndex` / `findVectorIndex` / `waitIndexOnline`。构造参数比 `HugeGraphBackend` 多一个 **`Neo4jDriver.Factory`**（第六参，可为 null → 用内建的 HTTP tx 驱动）；`ServerBaselineReader.withTransport(...)` 也拿它做 `remote` 通道的基线回读 |
| `core/backend/Neo4jDriver`（SPI）<br>`core/backend/Neo4jHttpDriver`（默认实现） | ❌ 不是 Bean，由 `Neo4jBackend` 内建工厂 `new` | **批次 2C-2b-2b 新增的覆盖点**：`Neo4jDriver` 是 `driver → session → (run \| beginTransaction)` 的最小 SPI，`Neo4jHttpDriver` 走 Neo4j 的 **HTTP transactional API**（不是 Bolt，按 `00-migration-plan.md` §2.2 不引 `neo4j-driver`）。**宿主覆盖方式两条**：① 只想换传输（例如接平台自己的 Bolt 连接池 / 内网代理）→ 注入 `GraphBackends` Bean 后 `registerBackend("neo4j", new Neo4jBackend(transport, env, clock, sleeper, embedding, 自己的 Factory))`；② 想整体换后端 → `registerBackend("neo4j", 自己的 GraphBackend 实现)`。两者都会遮蔽内建工厂，`/deploy-graph` 的 `remote` 目标当场生效。**注意**：`Neo4jHttpDriver` 会把 `bolt://host:7687` 重写成 `http://host:7474`，所以走内建实现时 `NEO4J_SSH_FORWARD_PORT` 必须配 **7474**（§7） |
| `core/backend/GraphBackends` | ✅ `@Bean @ConditionalOnMissingBean`（2C-2c 起） | **实例级**注册表（与 `VectorStores` 同形态，不是 Node 的模块级全局）：内建工厂需要 `HttpTransport` + env 才能构造后端，做成静态全局就没法在对拍里注入。宿主自定义后端走 `registerBackend(id, impl)`，**可遮蔽内建 id**（注册 `"neo4j"` 就覆盖内建工厂）；`resolveBackend(target)` 按 `GraphBackends.backendIdOf(target)` 选后端，缺省与空白一律回落 `neo4j`；未知 id 报 `UNKNOWN_GRAPH_BACKEND`，非法实现报 `INVALID_GRAPH_BACKEND`。判据同 2C-2a：**宿主有替换需求**（例如接平台自己的图库适配层）就该覆盖 |

> 这一批交付时消费端点仍是 501，**唯一接上装配链的是 `HttpTransport`**
> （`@Bean @ConditionalOnMissingBean`，默认 `JdkHttpTransport`）——Milvus / embedding / HugeGraph
> 三条外呼链路都指向它，缺了这个 Bean 宿主就无法以 starter 方式 `@Import` 进平台。
>
> **2C-2c 把剩下的装配链接完了**：`GraphBuilderServerConfiguration` 现在有 **16 个 `@Bean`**，
> 部署链路一条不缺——`deployTargets` → `sshTunnels` → `embeddingService` / `graphBackends` /
> `vectorStores` → `graphDeployer` → `deployOrchestrator` → `serverBaselineReader`，
> 全部带 `@ConditionalOnMissingBean`。`core` 侧**一行 Spring 注解都没有**：环境变量视图由私有的
> `deployEnv(properties)` 翻译成 `Map<String,String>`（键名就是 Node 的 `process.env` 名），
> 时钟传 `System::currentTimeMillis`，sleeper 传 `null`（走各自默认）。
> 宿主想改哪一环就覆盖哪个 Bean；想整体换掉「真的写库」那一步，覆盖 `DeployOrchestrator` 即可
> （单方法 `ObjectNode deployGraph(JsonNode opts, Consumer<ObjectNode> onProgress)`）。

**批次 3D-3 新增的抽取引擎接缝**（⚠ 现 `@Bean` 总数 **18**：`offlineConfigStore` / `offlineModel` 两个已随内网信封模块删除）：

| 组件 | 是不是 Bean | 说明 |
| --- | --- | --- |
| `server/spi/ExtractEngineFactory` | ✅ `@Bean @ConditionalOnMissingBean` | 单方法 SPI：`create(JsonNode routeSpec, JsonNode entityTypes, JsonNode relationTypes, String rootTitle)` → 内嵌的 `@FunctionalInterface ExtractEngine`，后者也是单方法 `extract(ArrayNode docs, JsonNode options)` → `JsonNode`。**必须走 `@Bean` 而不能在 `@Service` 里自造**：它要读 `GraphBuilderServerConfiguration` 的 `private static modelEnv(properties)`（与 `llmClient` bean 同一份 env 视图）|
| `server/adapter/GraphExtractorEngineFactory` | ❌ 由上面那个 `@Bean` `new` | 默认实现：把 `RoutedExtractorLlm`（3D-2b，公网 OpenAI 兼容单通道）装进 `GraphExtractor`，返回 `extractor::extractFromDocsResumable`。**零新增依赖** |
| `core/extract/GraphExtractor` | ❌ 不是 Bean，每次 `create` 都 `new` | 与 `HugeGraphBackend` / `Neo4jBackend` 同判据：它带 LLM 通道与时钟依赖，跨请求复用会让一次抽取的进度回调漏到下一次。3D-3 把 `ResumableOptions` 的 7 个建造者访问器转 `public` 并加了只读 `snapshot()`，就是为了让 `server` 模块能构造它（包级访问器够不到）|

> ⚠ **覆盖 `LlmClient` Bean 覆盖不到 `/extract`（P2，SPI 方案的第一条硬约束）**：
> `GraphExtractorEngineFactory.create()` 自己 `new RoutedExtractorLlm(route, env, transport)`，
> 吃的是 `options.llmRoute` + `modelEnv(properties)`，与 `llmClient` bean **无关**。后果：换掉
> `LlmClient` 之后 `/fill-gaps`、`/audit-stream`、`/node-review`、`/enhance` 走新通道，而
> **`/extract` 仍打公网内置通道**——内网没有公网出口时表现为「只有建图失败、其它模型接口
> 正常」，极难排查。**正解（已落地）**：注册一个 `GraphExtractor.LlmCall` Bean——
> `GraphExtractorEngineFactory` 解析到它就不再造 `RoutedExtractorLlm`，分块 / 续跑 / 去重 / 守卫链
> 仍用内置 `GraphExtractor` 内核，与 `LlmClient` 指向同一个私有通道即可同源。
> 要连内核一起换（平台侧自有分块 + 编排）才整体覆盖 `ExtractEngineFactory`（上面那个接缝）。

> **为什么必须在「整引擎」这一层开接缝，而不是在 `_callLLM` 那层**：`GraphExtractor` 是
> `final` 的（30 个方法已被 `graphextractor-golden.json` 的 **381 例**逐字钉住；⚠ 现为 **379 例**——K 段那两条离线用例已随内网信封模块删除）⇒ **无法子类化**；
> 而 `POST /extract` 路由面的对拍必须在「整个 `GraphExtractor`」这一层打桩
> （Node 侧生成器就是把 `tools/graph-extractor.js` 在 `require.cache` 里整体换掉的）。
> 若只在 `_callLLM` 层打桩，路由面用例会被内核行为污染，**3D-2b（内核）与 3D-3（路由）
> 两批语料的边界就糊了**（`03-parity-testing.md` §3.20 段 F 的第 2 条口径）。
>
> 宿主覆盖示例（与 `DocumentTextExtractor` / `SshTunnelTransport` 同一套路）：
>
> ```java
> // 接平台侧统一的抽取网关：声明同类型 Bean 即整体替换默认实现
> @Bean
> public ExtractEngineFactory platformExtractEngineFactory(PlatformExtractGateway gateway) {
>     return (routeSpec, entityTypes, relationTypes, rootTitle) ->
>         (docs, options) -> gateway.extract(routeSpec, docs, options);
> }
> ```
>
> ⚠ 覆盖后有三条契约仍由 `ExtractService` 保证、**不会**跟着变：①三条通道的**次序**
> （ID 直连 → 路径前缀降级 → 才轮到引擎）；②`docs[i]` 的 `id` / `title` 命名
> （`fileName + '#chunk' + (i+1)` / `fileName + ' 第' + (i+1) + '段'`）；③断点缓存的摘要键与
> 全失败 502 的判定（`entities` 为空**且** `failedDocs.length >= total`）。
> ⇒ 自定义引擎的返回体必须含 `entities` / `relations` / `stats` / `failedDocs` 四个键，
> 否则 `resume` 的计数会失真。`options` 里能读到的是 `gleaning`（**严格** `!== false`）与
> `concurrency`（路由恒传 **5**）。

## 5. 与宿主的冲突点

### 5.1 Jackson

本工程**不注册自定义 `ObjectMapper` Bean**，一律走 `Json.mapper()`（`core` 内部的单例）。
原因是写盘产物必须与 Node 版逐字节一致：两空格缩进、`": "` 分隔、不转义非 ASCII、保留插入序。
宿主的 `spring.jackson.*` 配置**不会影响** `core` 的序列化结果，这是刻意的。

反过来，控制器返回的 `ObjectNode` 会经宿主的 `HttpMessageConverter` 序列化。
由于返回的已经是构建好的 `ObjectNode`（键序在构建时就定死了），宿主的
`MapperFeature.SORT_PROPERTIES_ALPHABETICALLY` 之类的设置也不会改变输出顺序。
但**如果宿主开启了 `SerializationFeature.INDENT_OUTPUT`，响应体会变成缩进格式**——
Node 版是紧凑输出，需要在宿主侧关掉，或为本工程的路径单独配一个 converter。

### 5.2 异常处理

`GlobalExceptionHandler` 是 `@RestControllerAdvice`，**全局生效**。其中
`@ExceptionHandler(Exception.class)` 会把平台任何未捕获异常都翻译成
`{success:false,error:{code:"INTERNAL_ERROR",...}}` + 500。并入多业务线的平台时这通常不可接受。

处理方式（任选其一）：

```java
// 方式一：给 advice 加 basePackages 限定（改一行注解）
@RestControllerAdvice(basePackages = "com.graphbuilder.server.web")

// 方式二：在宿主里排除这个 Bean，自己实现同样的三种响应形状
@ComponentScan(basePackages = "com.graphbuilder.server",
        excludeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
                classes = GlobalExceptionHandler.class))
```

三种响应形状必须保留（前端按此解构，见 `02-api-contract.md` §1）：
普通 `{success,error}`、校验失败追加 `validation`、门禁阻断追加 `details` + 409。

> ⚠ **第四种形状：批次 3E-1 的 `node-review` 用裸壳**（`02-api-contract.md` §1 的第三个例外）——
> 成功 `{items,generatedAt}`、失败**裸** `{"error":"一句话"}`（`error` 是**字符串**、没有 `code`）。
> `NodeReviewService.handle` **自己 catch 住一切**并返回 `Result(status, body)` ⇒ 正常情况下
> **不会有异常冒到 advice**；但如果宿主在更外层（Filter / 其它 advice）拦截并改写成
> `{success:false,error:{code:…}}`，前端按裸壳解构就会静默拿到 `undefined`。
> 并入时请把这条路径加进宿主的「不改写响应形状」白名单。

> ⚠⚠ **第五种形状：批次 3E-2 的 `audit-stream` 是 SSE 帧流**（`02-api-contract.md` §1 的第四个例外）——
> `text/event-stream; charset=utf-8`，每帧 `data: <紧凑 JSON>\n\n`，**HTTP 状态码恒 200**。
> `AuditStreamController.auditStream` 返回 **`void`**、直接写 `HttpServletResponse.getOutputStream()`
> 并逐帧 flush ⇒ **不经过 `HttpMessageConverter`、也不经过 `@ControllerAdvice`**，宿主的
> 「统一响应包装」advice 天然拦不到它（这是好事）。但有三件事必须注意：
> ① 宿主若有 **`ResponseBodyAdvice` 之外的 Servlet Filter** 会缓冲或改写响应体（gzip / 加密 /
> 统一包装），必须把这条路径排除，否则帧被攒到最后一次性吐出、前端进度条失去意义；
> ② **异常不能冒出去**：Node 的 `handleAuditStream` 由外层 `.catch` 兜底（`console.error` + `res.end()`），
> Java 侧 `AuditStreamService.stream` **自己 catch 住一切**并只记日志 ⇒ 一旦有异常冒到宿主的
> advice，响应头**已经发出**（200 + `text/event-stream`），advice 再写标准壳就会变成
> 「半截 SSE + 一段 JSON」的畸形响应；
> ③ 失败**不体现在状态码上**：资产不存在 / 模板缺失 / 模板损坏 / 大图悬挂边这四类都是
> 「**零帧或半截帧后断流**」，宿主的健康统计与告警不能按 5xx 计数（详见 `02-api-contract.md` §2.6）。

### 5.3 路径前缀与静态资源

- 控制器硬编码 `/api/org-graph/*`、`/healthz`、`/api/health`，批次 3E-1 的
  `/api/graph-builder/tools/node-review`（`GraphBuilderToolsController`，**另一个前缀**，
  网关分流规则见 `02-api-contract.md` §6 的 D 组），以及批次 3E-2 的
  `/api/org-graph/audit-stream`（`AuditStreamController`，**第三个控制器**；台账 #297 已把
  它从 `builder-agent` 前缀下摘出，与其余 `/api/org-graph/` 端点同属一个前缀，网关可整体切换）。
  若平台有统一前缀
  （如 `/platform/graph-builder/...`），用 `spring.mvc.servlet.path` 或在网关层重写，
  **不要改 `@RequestMapping`**——前端与网关分流规则都按原路径写。
- ⚠ **批次 V7 起还有第四个前缀 `/api/vector-qa/**`**（`VectorQaController` 的 `/**` 兜底
  + `VectorQaRouter` 的 **19** 条映射规则）。它**必须整条前缀一次切**、**不可与 Node 双跑**：
  两侧的 `prune` 都会删过期任务目录，双跑等于互删对方的数据
  （`02-api-contract.md` §7.6 的 nginx 块里已有那条 `location /api/vector-qa/`，
  结论一行没变，见 `05-vector-qa-migration-plan.md` §10.2）。
  未匹配的 `/api/vector-qa/**` 是 **404 `VECTOR_QA_NOT_FOUND`「接口不存在」**
  （**不是** `ORG_GRAPH_ROUTE_NOT_FOUND`）；`OPTIONS` 在**匹配路由之前**就短路成
  **204 + 三条 CORS 头**（`Access-Control-Allow-Origin: *` /
  `Access-Control-Allow-Methods: GET, POST, PUT, DELETE, OPTIONS` /
  `Access-Control-Allow-Headers: Content-Type`）⇒ **网关不要在这里再注入 CORS 头**，
  否则浏览器看到重复的 `Allow-Origin` 会直接拒。
  ⚠ **上面这两条都以「注册路径正确」为前提（批次 V8c）**：类级与方法级的
  `@RequestMapping` 是**拼接**不是覆盖 ⇒ 方法级只能写相对路径（`{"", "/**"}`）。
  V7 写的是绝对前缀，拼出来是 `/api/vector-qa/api/vector-qa/**` ⇒ 19 个端点在真机上
  **全部 404 `ORG_GRAPH_ROUTE_NOT_FOUND`**（正是本节上面那两项配置把未匹配路径统一送进
  `GlobalExceptionHandler` 的结果，看着像「前缀被 org-graph 吃了」）。
  ⇒ **并入宿主前先自证一发** `GET /api/vector-qa/env` 是 **200**；回归钉是
  `VectorQaControllerMappingTest`（台账 **#276**、`03-parity-testing.md` §3.41）。
  ⚠ **`OPTIONS` 那一发另有前提（批次 V8d）**：答它的**不是** controller，而是
  `VectorQaOptionsFilter`（在进 `DispatcherServlet` **之前**跑）。少了这个 Filter，
  Spring 会用 `HttpOptionsHandler` 抢答成 **200 + `Allow` + `Accept-Patch`**，
  `dispatch` 一次都不跑 ⇒ 状态码不对、头还多两条。
  ⇒ **并入宿主前再自证一发** `curl -i -X OPTIONS <base>/tasks` 是 **204 + 正好三条 CORS 头**；
  回归钉是 `VectorQaOptionsFilterTest`（台账 **#279**、`03-parity-testing.md` **§3.42**）。
  ✅ 顺带那条已知分歧（台账 **#277**：带 `Origin` 的**浏览器真预检**在 Java 侧是
  **403 `Invalid CORS request`**，Spring 的 `PreFlightHandler` 抢在 handler 前面答）
  **已由 V8d 关闭**——Filter 跑在 Spring 的 CORS 层之前，真预检现在也是 **204 + 那三条**；
  用户已拍板**同源部署**，所以 Java 侧**没有**配 allowed origins。
- `/healthz` 是 Node 版的存活探针路径。并入平台后如果平台有自己的 actuator 健康检查，
  保留 `/healthz` 也无害（它是裸响应 `{ok,service,time}`，不套 `{success,data}`）。
- 本工程的 `application.yml` 设了 `spring.web.resources.add-mappings: false`
  与 `spring.mvc.throw-exception-if-no-handler-found: true`，目的是让未匹配路径走
  404 契约（`ROUTE_NOT_FOUND`）而不是返回 index.html。**并入宿主时这两项应删掉**，
  否则会影响平台自身的静态资源与 SPA 路由。
- 本仓另有一层**默认开启、可整体退避**的前端托管（`WebStaticConfiguration`）：
  `graph-builder.web.dist-dir`（env `WEB_DIST_DIR`，本仓 yml 默认 `web/dist`）指向的目录里
  **有 `index.html`** 才注册 `/**`，否则一条都不注册、行为与从前完全一致。
  判据收窄到 index.html 是为了防「宿主工作目录下碰巧有个同名 `web/dist`」把宿主自己的
  SPA 路由盖掉；`GraphBuilderProperties.Web.distDir` 的**字段默认值是 `null`**，
  `web/dist` 这个默认只写在本仓 yml 里 ⇒ 宿主 `@Import` 本配置类而不加载本仓 yml 时天然关闭。
  宿主自己有前端网关时用 `WEB_DIST_DIR=`（空串）显式关掉。
  ⚠ 开启后未匹配路径改由 `ResourceHttpRequestHandler` 抛 `NoResourceFoundException`
  （不再是 `NoHandlerFoundException`），`GlobalExceptionHandler` 对两者给出**同一个** 404 响应体，
  所以 `/api/*` 打错路径的对外行为不变；只有非接口路径（前端深链）才回落 index.html。
- ⚠ 本仓 `application.yml` 顶上还有一条 `spring.config.import: "optional:file:config/config.yml"`
  （独立部署的外置配置，样例见仓内 `config/config.yml.example`）。**这条 import 是写在 yml 里的，
  随 yml 一起生效**：宿主只 `@Import` 本仓配置类而不加载本仓 yml 时天然没有它；宿主若整份复用
  本仓 `application.yml`，则宿主**进程工作目录**下若恰好有个 `config/config.yml` 会被读进来。
  `optional:` 前缀保证文件不存在时零影响；嫌多余可在宿主自己的配置里覆盖 `spring.config.import`
  （Spring 的属性是后者整体覆盖前者，不是追加）。

### 5.4 请求体大小

`BodyLimitFilter` 只拦 `/api/org-graph/` 前缀，不会误伤平台其它接口。
但 Tomcat / 网关自身的 `maxPostSize`、`max-swallow-size` 仍然生效：
返回 413 之后必须把客户端剩余请求体吞掉，否则连接被 RST、前端拿不到错误体，
所以独立部署时设了 `server.tomcat.max-swallow-size: -1`。并入宿主时请确认平台的等价配置。

⚠ **批次 3E-2 起有两个端点不受这个过滤器管辖，批次 V7 又加了一整条前缀**，宿主自己限流时别把它们算进去：

| 端点 | 上限 | 超限行为 |
| --- | --- | --- |
| `POST /api/graph-builder/tools/node-review` | **无上限**（`BodyLimitFilter` 只拦 `/api/org-graph/`，Node 侧的本地 `parseBody` 也没有上限） | 不超限；要限流只能在网关加 |
| `POST /api/org-graph/audit-stream` | **64MB**，由 `AuditStreamController.readBody` 自己数 | **不返回 413**：超限与解析失败一起吞成**空对象**，随后推一个 `{type:"error",message:"缺少图谱文档"}` 事件，HTTP 仍是 **200** |
| `/api/vector-qa/**`（**整条前缀**，批次 **V7**） | **20MB**（`VectorQaRouter.MAX_BODY_BYTES`），由 `VectorQaRouteContext.body()` 自己数 | **413 `REQUEST_TOO_LARGE`**「请求体超过 20 MB」。⚠ 上限刻意住在这里而**不是** Filter：Node 的 `parseBody` 是「**先累积再判长度**」，且超限之后的分片仍要**读掉但不再累积**（`bodyOver20MbIs413` 与 `bodyChunksAfterTooLargeAreIgnored` 两例钉的就是这个次序），挪进 `BodyLimitFilter` 会变成「读之前就拒」⇒ 与 golden 分叉 |

⇒ Tomcat 的 `maxPostSize`（默认 2MB）与网关的 `client_max_body_size` 都必须放到 **≥64M**，
否则大图审核会在到达控制器之前就被容器截断（Node 版没这个问题：它自己读 socket）。
vector-qa 那条前缀要 **≥20M**（已被上面的 64M 覆盖），但**网关的 413 与 Java 的 413 形状不同**：
网关先拦下就轮不到 `VectorQaRouteContext` 给 `{success:false,error:{code:"REQUEST_TOO_LARGE",…}}` 那个壳，
前端拿到的是网关自己的 HTML/裸文本 ⇒ **务必把网关的上限放在 20M 以上**，让 Java 来报这个错。
SSE 那条还要 `proxy_buffering off` + 足够长的 `proxy_read_timeout`（分治审查一次可能几分钟）。

### 5.5 认证

Node 版**不做任何认证**（依赖内网边界）。本工程也不引入认证逻辑，
以免与平台的鉴权体系打架。并入后应由平台的过滤器 / `SecurityFilterChain` 统一接管
`/api/org-graph/**`。注意发布与审批端点（`/publish`、`/publish-requests/**/approve`）
需要平台侧配上操作审计——`AssetStore.appendAudit` 记的是业务审计（谁发布了哪个版本），
不替代平台的访问审计。

### 5.6 日志：`AppLog` 与 slf4j 是两套

上游 commit `338b6c6` 把 Node 侧的日志收敛成 `tools/logger.js` 一个出口，Java 侧对应的是
`core/logging/{AppLog,AppLogger}.java`——**零 Spring 依赖**，自己拼好整行再直出：

```
<ISO-8601 UTC 毫秒> <LEVEL 左对齐 5> [<module>] <message> <meta JSON>
2026-11-12T03:31:30.123Z INFO  [org-graph] 部署任务开始 {"asset":"a1","version":"v1","targets":["remote"]}
```

| 事项 | 口径 |
| --- | --- |
| 级别 | `LOG_LEVEL=debug\|info\|warn\|error\|silent`，默认 `info`。低于阈值的**整行都不生成**（sink 一次都不调） |
| 输出端 | `error` / `warn` → `System.err`，其余 → `System.out`。**刻意不套日志框架**：框架会二次加前缀，`parity/dump-*.js` 逐字比对的 golden 就对不上了 |
| 脱敏 | `password` / `api[-_]?key` / `secret` / `authorization` / `cookie` / `credential` / `private[-_]?key` / `^token$` / `access[-_]?token` / `refresh[-_]?token` → `[REDACTED]`，递归生效。`max_tokens` / `tokenUsage` 这类**用量**字段不受影响（`token` 整词匹配） |
| 截断 | 单个字符串 300 字、异常 stack 2000 字，超出补 `…(+N字)`；数组只留前 20 项，超出折成一条 `…(+N项)`；对象嵌套超过 3 层折成 `[object]` |
| 异常 | `errorFields` 的键序固定 `error` → `errorCode` → `statusCode` → `stack`；值为 null 的键**整个不写**（对齐 `JSON.stringify` 丢 `undefined`） |
| 计时 | `log.timer()` 每条自动带 `durationMs`，且**恒排第一**；调用方同名键会覆盖它 |

**宿主接管有三条路，按侵入度从低到高**：

1. 只调级别：`AppLog.installLevel(properties.getLogLevel())`。默认装配已经做了这一步
   （`requestLogFilter` bean 的方法体里），所以 `config.yml` 里写 `log-level` 与导出
   `LOG_LEVEL` 环境变量**等价**；空串 / null 一律不动，不会把宿主装好的 sink 顶掉。
2. 换输出端（进平台的日志采集 / JSON 采集器）：`AppLog.install(new AppLog.Runtime(env, clock, sink))`。
   `sink` 收到的是**已经拼好的整行**，直接转投即可；`Runtime` 三个分量任一为 null 都回落默认。
3. 只改一处调用的落点：`AppLog.createLogger(module, sink)`——`GraphExtractor.LogSink` 与
   `ExtractService.logSink` 走的就是这条（⚠ 两者都**收窄成只收 error 级**，见
   `01-module-mapping.md` §6）。

⚠ **slf4j / logback 另算一套**：`logging.level.*` 管的是 Spring 与三方库的框架日志，
**管不到** `AppLog` 打出来的业务行。想把两边收成一份，就走第 2 条路把 `Sink` 桥到 slf4j；
但那样一来 `parity` golden 会红（前缀被框架重写），只建议在**不对拍**的部署里这么做。

`JsErrorName`（`core/error/JsErrorName.java`）是给「异常要在日志里长成 Node 那个样子」留的接缝：
实现 `jsName()` / `jsCode()` / `jsStatus()` 三个方法，`errorFields` 就会用 JS 侧的
`error.name` / `error.code` / `err.statusCode`，而不是 Java 类名（`GraphBuilderException` 这种
名字在 Node 侧根本不存在，直接用会让日志多一段前缀、golden 对不上）。
现成的实现有 `GraphBuilderException`、`RemoteServiceException`、`HttpTransportException` 与
`EmbeddingClient.HttpStatusException`（⚠ `RoutedLlmClient.LlmHttpStatusException` **没有**实现它——
那条例外自带 `statusCode()` 访问器，调用点自己取，不靠日志层折）。

### 5.7 Servlet 容器：`Content-Type` 会被**重新序列化**（批次 V8e）

⚠ **换容器会让三个响应头少一个空格**。Tomcat 对 `Content-Type` 有**特例**：它不把这个头当普通头存，
而是先**解析**成 `contentInfo`（媒体类型 + charset 两段）、提交响应时再**重新序列化**写回头表
⇒ `text/csv; charset=utf-8` 会变成 `text/csv;charset=utf-8`。探针实测（tomcat-embed-core **10.1.31**）
`setContentType` / `setHeader` / `addHeader` / 小写 `content-type` **四条标准 API 全部归一化**，
输入侧的各种变体（`charset =utf-8`、加引号、尾空格、`text/csv ;`、重复 charset）也**一个都救不回来**
⇒ **纯 Servlet API 表达不出带空格的字面量**。

工程里靠 `server/web/ContentTypeWriter` 绕过：标准 `setHeader` → 字面量与 `getContentType()`
逐字相同就**短路**（JSON 那条与全部 Mock 场景都走这一支）→ 否则**全程反射**剥
`ServletResponseWrapper` 链、拿到 `coyote.getMimeHeaders()`，**先 `setContentType(null)`** 清掉
`contentInfo`（`Http11Processor.prepareResponse` 会用它**覆盖**头表，所以这一步不能省）、
再逐字塞回去。三处受影响：vector-qa 的 CSV 下载与相似度矩阵下载、org-graph 的 SSE。

| 宿主环境 | 结果 |
| --- | --- |
| Tomcat（缺省，形态 A 的 fat jar 就是它） | wire 上**逐字**带空格，与 Node 一致 |
| **Jetty / Undertow**（形态 B 里宿主自带的容器） | 反射**静默降级** ⇒ wire 回到「少一个空格」。⚠ **功能不受影响**（RFC 9110 的 OWS 规则下两者等价），但**逐字对拍会红**，别把它当回归去追 |
| 升级 Tomcat 后改了 `ResponseFacade#response` 字段名或 `getCoyoteResponse()` 签名 | 同上（降级）。回归钉是 `ContentTypeWriterTest` 里那颗「真 connector `Response`」的用例 ⇒ **它会红**，那就是信号 |
| `MockHttpServletResponse`（单测） | 不归一化 ⇒ 字面量原样保留，走短路，**零行为变化** |

⚠ **同族第四处刻意没修**：`POST /api/graph-builder/tools/node-review` 的
`application/json; charset=utf-8` 走 `ResponseEntity`，要修就得改成正文自己写
`HttpServletResponse`（序列化路径会从 `MappingJackson2HttpMessageConverter` 换成手写）
⇒ 牵连面比这个空格大得多。**charset 那半段是保住了**（这才是实质），少的只是那个语义无关的空格。

⚠ **另一条与容器无关、但同样只在真机上暴露的陷阱**：**关停路径上别用 `System.Logger`**。
JDK 内建的 `LoggerFinder`（`sun.util.logging.internal.LoggingProviderImpl$JULWrapper`）把
`System.Logger` 接到 **JUL** 上，Boot 再用 `SLF4JBridgeHandler` 把 JUL 接到 logback；
而 `java.util.logging.LogManager` **自己**注册了关停钩子（`LogManager$Cleaner`），
JVM 关停时它先 `reset()` 掉**所有** JUL handler ⇒ **桥被拆、日志静默丢失**。
现象极难归因：`vector-qa` 的优雅关停**行为全对**（作业取消、盘上 `cancelled`、无孤儿进程），
只有那行日志不见了。`VectorQaLogSink.SYSTEM` 因此走 **SLF4J**（logger 名仍是字面量
`com.graphbuilder.server.vectorqa`，运行期输出形状与级别过滤都不变）。
⚠ 工程里其余四个用 `System.Logger` 的 server 类（`AuditStreamService` / `DeployService` /
`SshTunnels` / `MinaSshTunnelTransport`）都**不在关停路径**上 ⇒ 刻意未改；
宿主若要在自己的 `@PreDestroy` / shutdown hook 里打日志，**同样别用 `System.Logger`**。

⚠ **第三条同样只在真机上暴露的陷阱（批次 V8f）：双路径 / 多线程的互斥不能用「顺序调用」钉**。
`vectorQaMaintenance` 这个 Bean 有**两条**关停路径——`@Bean(destroyMethod = "stop")` 那一条
与它自己在 `start()` 里装的 JVM shutdown hook（`vector-qa-shutdown`）——真机 `SIGTERM` 下
Spring 的 `SpringApplicationShutdownHook` 正在关上下文，两条路**同一毫秒并发**进来。
此时「第一路收完之后队列已空 ⇒ 第二路一无所获」这个直觉**是假的**：
`VectorQaJobRegistry.cancelTaskWork` 对**活跃**运行只置 `cancelled` 标志、**不清** `runActive`
（清它是 waiter 线程在子进程退出**之后**的事）⇒ 两路都数到同一个作业、各打一行日志、
各发一发 SIGTERM、各等一轮 `kill-wait-millis` ⇒ **关停墙钟可能翻倍**，
而上面 §5.4 / §8.3 那个「`TimeoutStopSec` **> 10 s**」的口径是按**一轮**算的。
互斥因此做在 `VectorQaJobRegistry.cancelAllInFlight()` 里的**逐 job 认领**上
（`shutdownClaimed`：认领到的才取消 / 才等 / 才计数，没认领到的立刻返回 `0`）。
⚠ **宿主不要「顺手」把 `VectorQaMaintenance.cancelInFlight()` 改成 `synchronized` 去重**：
抢 `this` 的监视器会让后到那一路**阻塞着**等前一路把 5 s + 5 s 走完 ⇒ 墙钟照样翻倍；
也**不要**加「只取消一次」的一次性闸门——那会让两路之间**新排进来**的作业永远没人取消。
⚠ 宿主若**覆盖** `vectorQaMaintenance` Bean（把清理交给平台定时任务），
两条路径就都换成平台自己的了 ⇒ 互斥得由平台保证（§4 的覆盖点表已记）。

⚠ **第四条同样只在并发下暴露的陷阱（批次 V8g）：取消对 `pumpRuns()` 必须原子**。
V8f 把互斥做在**逐 job 认领**上，但「认领」在 `lock` 里、「按 `taskId` 逐个取消」留在**锁外** ⇒
取消**活跃**那条会让 waiter 走 `finishRun` 清掉 `runActive`，紧接着 `pumpRuns()`
把**排队**那条提起来**真启动一个子进程**；若第二轮 `cancelTaskWork` 恰好在 `job.child`
还没赋值那一刻看到它，就会**只置 `cancelled`、一发 `terminate()` 都发不出去**。三个后果：
关停期间**白起一个子进程**（真机上是孤儿，靠 worker 的父 PID 看门狗 ≤3 s 自退）、
盘上停在 **`queued`**（要等下次 `StartupReconciler` 收敛成 `interrupted`）、
测试侧 `awaitIdle` **空转满 10 s** 后失败。
⚠ 这类竞态是**间歇性**的（实测 ≈1/11），**单跑那 1 例是绿的**、整类连跑 10 次也全绿 ⇒
**一律当缺陷查到底、不许靠复跑洗绿**；钉法是给假协作者加**延时旋钮**
（`RecordingLauncher.signalDelayMillis`：发完信号卡在调用方线程里 400 ms）把窗口放大成**必然命中**。
⚠ 宿主**别**把取消循环挪回锁外（反向验证 `G01` 实测 1 红），也**别**把 `await(active.exited, …)`
挪进锁里——那是**自锁**（`G02` 实测 5 红、整类从 ≈11 s 变 **81.32 s**）。
⚠ **Node 侧没有对位物**（单线程 ⇒ 那个循环天生原子）⇒ 这一面**零 golden**，只能靠单测钉。

⚠ **第五条陷阱（批次 V8h）：关停路径上的日志必须赶在 logging 系统 teardown 之前写完**。
Spring Boot 的 `logging.register-shutdown-hook` **缺省就是 `true`**（工程的 `application.yml` 里**没有**这个键 ⇒ 吃缺省），
于是 `LogbackLoggingSystem.getShutdownHandler()`（字节码就是 **`LoggerContext.stop()`**）被挂进 Spring 自己的
`SpringApplicationShutdownHook`，而那个 hook 是**三步顺序**的：
① `contexts.forEach(this::closeAndWait)`（**同步**关上下文——`@Bean(destroyMethod = …)` 就跑在这一步里面，
之后按 `TIMEOUT = 10 min` 轮询 `isActive()`）→ ② … → ③ **`handlerActions.forEach(Runnable::run)` = 停日志系统**。
⇒ **上下文一关完，logback 就死了**；那之后再写的日志一个字都落不了盘（不报错、静默丢失）。
⚠ 本工程的具体形态：`vectorQaMaintenance` 有**两条**关停路径（`destroyMethod = "stop"` 与 `start()` 自己装的
JVM shutdown hook `vector-qa-shutdown`），真机 `SIGTERM` 下两者**并行**；hook 那一路**没有**关上下文的开销、
天生有 head start ⇒ **几乎总是它抢到作业**，而它要等满 `KILL_WAIT_MILLIS`（无视 SIGTERM 的子进程是 5 s + 5 s）
**才写那行日志** ⇒ 如果 `stop()` 认领不到就**毫秒级返回**，`context.close()` 立刻走完、logback 在 t+ε 就被停
⇒ 那行**落进死 appender**。实测症状：行为面**全对**（盘上 `cancelled`、子进程收干净、零孤儿），
只有日志 `grep -c` = **0**、且**整个关停阶段无任何输出**。
⚠ 修法是一个「**关停轮次闩**」：**后到那一路必须 join 先到那一路的完整一轮（含日志语句本身）才返回**，
于是 `stop()` 把 `context.close()` 挡住 ⇒ logback 还活着 ⇒ 那行**必然落盘、且只有一行**。
join **有上界** `ROUND_JOIN_MILLIS = KILL_WAIT_MILLIS * 2 + 1000` ≈ **11 s**（≪ Spring 自己的 10 分钟）⇒ 不会把关停挂死。
⚠ **宿主侧要注意三件事**：
① `TimeoutStopSec` 要留够（**> 10 s，建议 60**）：`stop()` 现在会**阻塞**到本轮关停（含 join）做完，
所以关停墙钟可能比「两路并行」时**多几秒**（串行化了「取消」与「关上下文」），但**不会翻倍**；
② 若**覆盖** `vectorQaMaintenance` 这个 Bean（例如把清理交给平台定时任务），**join 语义随之消失**
⇒ 平台必须自己保证「关停日志在 logging 系统 teardown 之前写完」；
③ **别用「把 `logging.register-shutdown-hook` 关掉」去修它**：那只是把症状掩盖（而且宿主自己的配置未必跟着改）；
同理也**别**把关停日志改成 `System.out.println` ——它能绕过 logback，但会丢掉时间戳 / 级别 / logger 名与宿主的 appender 路由。
⚠ **若宿主自己有其他「关停时写日志」的代码**（例如另一个 `destroyMethod`），同样要检查它是否跑在
`context.close()` **里面**：只有跑在里面才能挡住第 ③ 步；若它挂在**自己的** JVM hook 上（与 Spring 并行），
就得自己加一个同族的顺序闩。⚠ **Node 侧没有对位物**（单线程 + `console.log` 天生直达 stdout）
⇒ 这一面**零 golden**，只能靠单测（`theLatePathMustNotReturnBeforeTheShutdownLogLineIsWritten`）
+ 沙箱内的**真 JVM + 真 `SIGTERM`** 探针钉。

## 6. 与 Node 版并存

### 6.1 共用数据目录

两个版本读写**同一份** `data/`，格式完全一致（两空格缩进、键序保留、UTF-8 不转义中文、原子写）。
这是灰度与回滚的前提：任何时刻切回 Node 版都不需要数据迁移。

```
graph-builder.data-dir: /srv/graph-builder/data     # 指向 Node 版的 data/
```

Node 侧的 `data` 路径是硬编码的 `<repo>/data`，没有对应环境变量；
`DATA_DIR` 是 Java 侧新增的配置项。

容器化后需要把该目录挂成 PVC（或 hostPath），两个 Deployment 挂同一个卷。

### 6.2 锁：写路径必须整组切换

per-asset 锁只在**进程内**生效（Node 是 `Map<assetId, Promise>`，Java 是
`ConcurrentHashMap<String, ReentrantLock>`）。两个进程同时写同一资产会丢更新。

因此：

- **同一时刻只能有一个进程接受写请求**。分流的最小单位是「写路径分组」而不是单个端点
  （A 组：`/assets/**`、`/save`、`/publish`、`/draft-restore`）。
  A 组的前缀会把 `/assets/{id}/{latest,audit,content,entities,diff}` 一并收进去；
  它们只读、无写副作用，跟着整组切即可，也可以按**精确路径**单独放进 B 组先灰度。
- 只读与计算类端点（B 组：`/status`、`/load`、`/template(s)`、`/validate`、`/release-gate`、
  `/quality/**`、`/reviews`、`/review-session`）可以逐端点灰度。
- 增强与审核写路径（B2 组：`/enhance/proposals`、`/enhance/proposals/task`、`/reviews/decide`）
  写的都是 `quality/{proposals,reviews}/*.json`，两个实现的文件格式逐字节相同，**不进 A 组**、
  不需要停机窗口；但 async 任务表是**进程内存**（TTL 30 分钟），`/enhance/proposals` 与其 `/task`
  **必须同切**，否则跨实现轮询必然 404 `TASK_NOT_FOUND`。分组口径见 `00-migration-plan.md` §5.1。
- 采纳与应用（**B3 组**：`/reviews/apply`，批次 2B-2 起）**随 A 组一起切**，不能与 A 组分别灰度。
  它会 `saveDraft(force:true)` 覆盖 `drafts/org-graph-draft.json` 与 `drafts/source-model.json`，
  并把旧草稿归档到 `drafts/history/`——写副作用与 `/save` 同级。两个实现同时接受 apply 会丢更新，
  甚至互相归档对方的产物，所以要么停机窗口，要么全集群单副本。
- 抽取链路（**B5 组**：`/extract`、`/extract-progress`，批次 3D-1a 立、**3D-3 解除约束**）
  **两者必须同切**：进度表 `ExtractProgressRegistry` 是**进程内存**，写入方是 `POST /extract`
  的三个回调，只切 GET 那半边会让前端轮询**恒得 404**（与 B2 / B4 同一类约束）。
  ⚠ `/extract` **不能纯按只读口径灰度**：零模型通道会写 `source-model.staged.json`
  （并往 `metadata` 里记 `sourceDigest` / `sourceModelFile`），LLM 通道会写
  `<asset>/drafts/extract-cache/`。staged 源模型两侧按 Node 同口径 `normalize`、**逐字节相同**，
  灰度期交替命中不会产生无谓 diff，但**稳妥做法是与 A / B3 组同批切**。
- 多副本部署 Java 版时锁同样失效——**先单副本**，或在 `AssetStore` 覆盖实现里换成
  `FileChannel.lock()` / 分布式锁（Phase 2 计划项）。同理，B2 / B4 / B5 三张进程内存表
  （增强任务表 / 部署进度表 / 抽取进度表）在多副本下都需要网关按 `taskId` / `deployId` /
  `jobId` 粘性路由。

详见 `00-migration-plan.md` §5。

### 6.3 501 出口

未移植的端点返回 `501 ORG_GRAPH_NOT_PORTED`，响应体里带「请路由到 Node 版」的提示。
网关据此把这些路径继续指向 Node。**批次 3E-1 之后这条出口在全工程范围内已无用户**。
⚠ 遗留收口轮曾把它拆成**两个工厂**；**台账 #298** 删掉了长期无调用方的 `NotPorted.raise`，
网关侧如今只剩「能力缺口」一个出口：

| 工厂 | 什么时候用 | message 形状 |
| --- | --- | --- |
| `NotPorted.capability(endpoint, requirement)` | 端点**已移植**、只是当前进程缺运行期能力 | `端点 X 缺少运行期能力：宿主未注册 DocumentTextExtractor 适配器（POI / PDFBox 缺席）。过渡期请把该请求路由到 Node 版，补齐方式见 §4` |

唯一在用的是它：`server/service/DocumentParseService.java:102`（宿主排除 POI / PDFBox 时）。
⚠ 它是**条件性** 501，**不要拿它做灰度回退**——补齐依赖比切流量便宜得多（§4 的 Bean 覆盖点）。

**批次 3D-3 交付 `POST /extract` 之后，`/api/org-graph/*` 的无条件 501 清单已清零**：
51 个（方法, 路径）组合**全部实现**（3D-1a 交付 `/extract-progress` 时还剩 1 条，
3D-1b / 3D-2a / 3D-2b 三批各 0 个端点、只补内核，3D-3 把最后的路由编排接上：
ID 直连 → 路径前缀降级 → `getLLMRoute()` → 分块抽取 → 全失败 502
`ORG_GRAPH_EXTRACT_ALL_FAILED` → `pruneExtractCache`）。加上条件性 501 早在 2D-2 就归零，
⇒ **网关不再需要按路径灰度分流，整个 `/api/org-graph/` 前缀可以一次性切到 Java 版**
（`02-api-contract.md` §6 已给出推荐配置）。

**批次 3E-1 交付 `POST /api/graph-builder/tools/node-review` 之后，全工程无条件 501 归零**
（它本来就不在 `/api/org-graph/` 前缀里，属 D 组独立域 ⇒ 端点计数仍是 **51**、本批 **0 个新端点**）。

**批次 3E-2 交付 SSE 审核流之后 Phase 3 全部收尾**：`POST /api/org-graph/audit-stream`
（`handleAuditStream`，`routes/org-graph.js:2367`）落地 ⇒ `/api/org-graph/` 下归 Java 的
（方法, 路径）组合是 **52** 个。⚠ 它**从来不是 501 出口**——此前 Java 侧没有对应映射时
它落 `/**` 兜底给 **404**，前端表现为「AI 语义分析永远服务不可用」。
**台账 #297 之后**：路径已挪到 `/api/org-graph/audit-stream`；对话建图与
`proxyBuilderAgent` 整体移除，`builder-agent/**` 前缀不再存在（Java 落 `/**` 兜底给
**404** `ORG_GRAPH_ROUTE_NOT_FOUND`），网关也**不要**再给这个前缀写任何 `location`。

> ⚠ **不要把剩下的那条 501 当灰度回退用**：`server/service/DocumentParseService.java:102`
> 是**条件性**的——只在宿主主动排除 POI / PDFBox 时，`docx` / `pdf` / `xlsx` / `xls`
> 四个扩展名的 base64 通道才退回 501（§4）。独立进程的 fat jar 自带这两个依赖 ⇒ 永远走不到。
> 「网关对 501 做一次 `proxy_next_upstream` 到 Node」这条兜底**在全工程已经没有稳定触发点**，
> 保留它只会掩盖装配缺失。

> ⚠ **`node-review` 的未配模型是 502，不是 503**（批次 3E-1）：`LlmClient` 没有路由时它返回
> **`502`** + **裸** `{"error":"AI 审核服务调用失败：未配置 LLM API Key"}`，
> 与 `/fill-gaps` 的 `503 ORG_GRAPH_LLM_UNAVAILABLE` **不同族**。
> 这个端点还有第三处专有形状：**响应不套 `{success,data}` 标准壳**——
> 成功是 `{items,generatedAt}`、失败是**裸** `{"error":"一句话"}`（**不是** `{"error":{…}}`，
> 也没有 `error.code`）⇒ 网关与前端**只能按 HTTP 状态码分支**，`jq '.error.code'` 恒为 `null`。
> `Content-Type` 逐字是 `application/json; charset=utf-8`（**分号后带空格**，与 Node 一致；#207）。
> 它也**没有 500 兜底**：外层 catch 把任何未预期异常折成 502 `未知错误`。

> ⚠ **切整前缀的唯一前提是 Java 侧装配好 `LlmClient`**：否则 `/fill-gaps`
> 与 `/extract` 的 **LLM 通道**都会 503 `ORG_GRAPH_LLM_UNAVAILABLE`（`/audit-stream` 更隐蔽，
> 它 fail-open 成 200 并推一个 `warning` 事件）。`/extract` 的**前两条通道零模型调用**，未配模型也照常 200
> ——这是它与其它 AI 端点最大的不同，见下面那条 ⚠。
>
> ⚠ **`/extract` 的 503 只在第三条通道**（批次 3D-3）：`getLLMRoute()` 在 ID 直连与
> 路径前缀两条通道命中时**一次都不调** ⇒ 「按 501/503 回退 Node」的兜底对前两条
> 既**不需要**也**不生效**（它们本来就是 200）。另有三处必须知会前端与网关：
> ①`data` 有**两套键序**（零模型 8 键含 `document` / `mode` / `sourceModel` / `validation`，
> LLM 只有 `entities, relations, stats, resume`），必须按 `mode` 是否存在分支；
> ②全失败是 **502** `ORG_GRAPH_EXTRACT_ALL_FAILED`（文案带块数与首条原因），
> 且此时**不清断点缓存**，重试能复用已成功的块；③请求体上限 **64MB**
> （在 `LARGE_BODY_PATHS` 里）。
> 零模型通道还有**写副作用**（`source-model.staged.json` + `metadata.sourceDigest` /
> `sourceModelFile`），因此它与 `/save`、`/reviews/apply` 同组切换更稳（§6.2）。

> ⚠ **`/fill-gaps` 的 503 不是 501**（批次 3B-1）：未配模型时它返回
> `503 ORG_GRAPH_LLM_UNAVAILABLE`「未配置 LLM API Key」，而**不是** `501 ORG_GRAPH_NOT_PORTED`。
> 所以「网关对 501 做一次 `proxy_next_upstream` 到 Node」的兜底策略**对它不生效**——
> 切了这条路径又没配模型，前端拿到的是 503 而不是回退到 Node。要么保证 Java 侧的
> `LlmClient` 有路由（`llm.api-key` 非空、env 里有厂商密钥，或按 §4 覆盖 `LlmClient` Bean）；
> 要么先别把 `/fill-gaps` 切过来。`/resolve-entities` **零模型调用**，无此顾虑。
>
> ⚠ **`/audit-stream` 比 `/fill-gaps` 更隐蔽**（批次 3E-2；原 `POST /audit` 已下线）：
> 它是 **fail-open** 的 SSE 流，未配模型时**既不 501 也不 503，而是 200**，
> 只把内核的 `llm` 填成 `未配置 LLM API Key` 并推一个 `{type:"warning"}` 事件，
> `findings` 只有确定性规则。任何基于状态码的回退兜底都不会触发，前端也看不出差别。
> 判据只能盯 `warning` 事件（或流结束后的 `done` 帧）：没有 warning 且 `done` 正常到达，
> 才说明语义审查那一路跑成了。


**部署写路径已整条落地，两条通道能力对等**：`GET /deploy-preview` 纯只读，
`POST /deploy-graph` 同步返回 `{status:"started", deployId}`、后台线程收敛，两者都可以按
`00-migration-plan.md` §5.1 的 **B4 组**灰度（`/deploy-graph` 必须与 `/deploy-progress` 同切，
进度表在进程内存）。`targets:["hg-remote"]` 走 `HugeGraphBackend`，`targets:["remote"]` 走
`Neo4jBackend.deployDocument`（批次 2C-2b-2b 已落地，写入主体与服务器基线回读都通了）。
任一路失败仍是 POST 200 `started`，失败落在进度表的 `targets[id].status:"failed"` 与审计
`results` 里，`deployedVersions` 不会写它——**不静默降级**。

> ⚠ **Neo4j 通道走的是 HTTP tx 端点，不是 Bolt**：`Neo4jHttpDriver` 会把
> `bolt://host:7687` 重写成 `http://host:7474`（`+s` / `+ssc` → `https`），库名取
> `NEO4J_DEPLOY_DATABASE`（缺省 `neo4j`）。**`NEO4J_SSH_FORWARD_PORT` 必须配 7474**，
> 否则隧道建好了也连不上（详见 §7 的告警）。宿主要保留 Bolt，注入自己的
> `Neo4jDriver.Factory` 或 `GraphBackends.registerBackend("neo4j", …)`（§4）。

**条件性 501 已归零**：`POST /parse-document` 的 base64 二进制通道
（`docx` / `pdf` / `xlsx` / `xls`）自批次 2D-2 起有默认实现，整条路径可以按只读口径
**整体灰度**，网关不再需要能力探测分流。残留的唯一条件是宿主主动排除了 POI / PDFBox
（两者是 `<optional>true</optional>` 依赖，独立进程的 fat jar 自带），
那时对应扩展名退回 501、服务照常启动（§4）。

> ⚠ 这个端点上 **Java 的行为优于 Node**：pdf 通道 Node 侧恒 500（`pdf-parse` 2.x 的 API 漂移），
> Java 侧正常返回 200。做端到端 diff 时这是**已登记的刻意偏离**，不是回归
> （`03-parity-testing.md` §7 #69）。

**绝不要让 501 出口被绕过**：返回「结构正确但内容为空」的假成功，比返回 501 危险得多
（前端会静默降级，用户以为功能可用）。这也是回滚触发条件之一。

### 6.4 启动自检

`StartupReconciler` 在启动时执行两项**幂等**迁移，与 Node 侧行为一致：

- `migrateAssetTemplates()` —— 把旧版本写在模板库里的私有模板收进资产目录；
- `reconcileManifests()` —— 剔除文件已不存在的版本条目，`active` 失效时回退到最后一个有效版本。

两个版本都会做这件事，所以谁先启动都安全。但**不要同时启动**（见 §6.2）。
manifest 解析失败时会先备份损坏文件再重建，绝不静默清空版本链；
如果日志里出现 `ORG_GRAPH_MANIFEST_CORRUPT`，立即回滚到 Node 版并检查备份文件。

两个错误码要分清（与 Node 一致，运维处置不同）：

| 错误码 | 触发条件 | 是否留下备份 | 处置 |
| --- | --- | --- | --- |
| `ORG_GRAPH_MANIFEST_UNREADABLE` | 文件存在但 **IO 读不出来**（权限、磁盘错误） | 否——文件本身不可读，无从备份 | 查权限与磁盘；修好后重试即可，数据未损 |
| `ORG_GRAPH_MANIFEST_CORRUPT` | 读出来了但 **JSON 解析失败** / 不是对象 | 是，同目录下 `org-graph-manifest.json.corrupt-<epochMillis>` | 先保住备份文件，人工修复后再操作；**不要**让服务继续写该资产 |

## 7. 配置对照表

前缀 `graph-builder`。`application.yml` 已把环境变量名对齐 Node 版，所以 docker-compose 的
`environment:`、k8s ConfigMap、systemd `Environment=` 里那份**环境变量清单**可以照搬。

> ⚠ 但「直接复用现有 `.env` **文件**」这句话不成立：**Spring Boot 不读 `.env`**（实测：把
> `.env` 放进进程工作目录、写 `DATA_DIR=/x`，默认启动完全忽略，数据目录仍是 yml 默认值）。
> `${VAR:default}` 只从「命令行 `--key=value` ＞ `-D` 系统属性 ＞ 真环境变量 ＞
> `config/config.yml`」这几个来源解析。要让 `.env` 生效必须由外部灌进环境：
> `docker run --env-file .env`、systemd `EnvironmentFile=`、或
> `set -a; source .env; set +a` 之后再 `exec java`。
> 独立部署推荐直接用仓内 `config/config.yml`（拷 `config/config.yml.example` 改值即可，
> 该文件已在 `.gitignore` 里，每套部署环境写自己的一份）。

> ⚠ 「已对齐」这句话在批次 3A 主体交付时**是不成立的**：离线三件套与 12 个厂商密钥键
> 一个都没绑，而 Spring 的宽松绑定只认 `GRAPH_BUILDER_LLM_*` 形式，宿主沿用 Node 的
> `.env` 时那些变量根本不生效（§7 #145）。3A-2 已逐个补齐，现在下表「环境变量」列的每个
> 名字都真的能被读到。新增配置项时**必须同步改 `application.yml`**，否则这一列又是空头承诺。
> ⚠ 批次 3A 的离线三件套——`llm.mode` + 四个 `llm.offline-*` 属性、`MODEL_MODE` + 三个
> `OFFLINE_MODEL_*` 环境变量——后来随内网信封模块**整体删除**（清单见 `01-module-mapping.md`
> 顶部那段），下表已不含它们。⚠ **配了也不会报错**（Spring 默认忽略未知属性），交付前必须拿
> 那份清单逐条核对配置模板，别指望启动失败来提醒自己。

| 配置项 | 环境变量 | 默认值 | Node 侧对应 |
| --- | --- | --- | --- |
| `data-dir` | `DATA_DIR` | `data`（相对**进程工作目录**；`data/` 与 `web/` 已迁入本仓，Node 版 `graph-builder` 仓待废弃） | 硬编码 `<repo>/data`（**Java 新增**） |
| `publish-approval-required` | `REQUIRE_PUBLISH_APPROVAL` | `true` | 同名 env |
| `draft-history-keep` | — | `10` | 硬编码常量 `DRAFT_HISTORY_KEEP`（**Java 开放为配置**） |
| `log-level` | `LOG_LEVEL` | 空（**不接管**） | 同名 env（`tools/logger.js`）。⚠ 走的是 **`AppLog`** 而不是 slf4j：非空时在装配期由 `requestLogFilter` bean 调 `AppLog.installLevel(...)` 桥接进去，留空则由 `AppLog` 自己读真环境变量并回落 `info`。级别口径与宿主接管的三条路见 §5.6 |
| `slow-request-ms` | `SLOW_REQUEST_MS` | `5000` | 同名 env（`server.js` 的慢请求日志）。超过该耗时的请求由 `RequestLogFilter` 额外记一条 `warn 慢请求` |
| `large-body-limit-bytes` | — | `67108864` | `LARGE_BODY_PATHS` 的 64MB |
| `default-body-limit-bytes` | — | `1048576` | `parseBody` 默认 1MB |
| `web.dist-dir` | `WEB_DIST_DIR` | 本仓 yml `web/dist`；`GraphBuilderProperties.Web.distDir` **字段默认 `null`** | 无对应（**Java 新增**：前端产物同源托管，目录里没有 `index.html` 即整体退避，见 §5.3） |
| `web.docs-dir` | `DOCS_DIR` | `docs` | `server.js` 里 `/docs/*` 的静态目录 |
| `web.tools-dir` | `TOOLS_DIR` | `web/public/tools` | `server.js` 里 `/tools/*` 的静态目录（目录请求回落该目录 `index.html`） |
| `template.builtin-dir` | `BUILTIN_TEMPLATE_DIR` | `graph-builder-templates` | 无对应（**Java 新增**：jar 内置模板库的 classpath 目录，启动时幂等补进数据目录；置空即关掉播种） |
| `template.default-key` | `DEFAULT_TEMPLATE_KEY` | 空（**关闭**） | 无对应；Node 侧此时是 400 `ORG_GRAPH_TEMPLATE_REQUIRED`（`routes/org-graph.js:3632`）⇒ 填上即**刻意偏离**契约 |
| `llm.base-url` | `LLM_ENDPOINT` | 空 | 同名 env |
| `llm.api-key` | `LLM_KEY` | 空 | 同名 env |
| `llm.model` | `LLM_MODEL` | 空 | 同名 env |
| `llm.path` | `LLM_PATH` | `/chat/completions` | 硬编码 |
| `llm.reasoning-effort` | `LLM_REASONING_EFFORT` | `low` | 同名 env |
| `llm.max-tokens` | `LLM_MAX_TOKENS` | `8192` | 硬编码 |
| `llm.timeout-millis` | `LLM_TIMEOUT_MILLIS` | `300000` | 硬编码 5 分钟 |
| `llm.provider-keys.*` | `DEEPSEEK_KEY` / `QWEN_KEY` / `KIMI_KEY` / `GLM_KEY` / `VOLCANO_KEY` / `SILICONFLOW_KEY` / `QWEN_EMBEDDING_API_KEY` / `QWEN_EMBEDDING_{ENDPOINT,MODEL,API_STYLE}` / `SILICONFLOW_EMBEDDING_MODEL` / `INTENT_EMBEDDING_ROUTE` | 空 | 同名 env（批次 3A）。**一张开放的直传表**，键名就是 Node 的环境变量名——路由表认的就是这些键，逐个建字段等于把 17 条路由的密钥槽位再抄一遍，漏一个就静默降级。⚠ 批次 3A 主体**忘了在 `application.yml` 里绑这 12 个键**（3A-2 已补，§7 #145）：Spring 的宽松绑定只认 `GRAPH_BUILDER_LLM_PROVIDER_KEYS_DEEPSEEK_KEY` 这种形式，**不会**自动把 `DEEPSEEK_KEY` 灌进 Map，所以必须逐个显式 `${KEY:}` 列出。宿主自己写 yml 时别省这一步 |
| `llm.provider-keys.EMBEDDING_CACHE_MAX_ENTRIES` | `EMBEDDING_CACHE_MAX_ENTRIES` | 空 = **20000** 条 | 同名 env（`tools/embedding-service.js` 的 `MEM_CACHE_LIMIT`）。⚠ 它不是厂商密钥，但**只能靠这张直传表进来**——`modelEnv` 的固定映射里没有它，漏绑就恒用默认值（与 #145 同一类静默降级）。它同时决定 `data/embeddings-cache.json` 的体积与**常驻堆**：1024 维单条常驻约 29KB（装箱 `DoubleNode`，Node 的紧凑数组约 8KB），20000 条 ≈ **580MB**，而 JVM 默认最大堆只有物理内存的 1/4 ⇒ 4GB 机器约 930MB，部署收尾的 `flushDiskCache` 直接 OOM（台账 #229）。经验公式「条数 × 29KB × 1.4 < -Xmx」，4GB 机器建议 **3000~5000**（Node 对 1g 容器的建议是 2000~3000）。落盘已改成逐条流式写 + `.tmp` 后 `move`，不再把整份缓存拼成一个 String（`01-module-mapping.md` §6）|
| `deploy.scene-vector-graph-id` | `SCENE_VECTOR_GRAPH_ID` | 空 | 同名 env。部署时强制使用的 graphId；留空回落到「资产解析出的 graphId」 |
| `deploy.closure-content-strict` | `CLOSURE_CONTENT_STRICT` | 空 = **`fail`** | 同名 env（上游 commit `7b1d6c1`；`tools/graph-backend/content-check.js` 的 `contentMode`）。内容级闭合校验的灰度开关：`fail`（默认）= 标题 / Scene 字段 / SceneText 文本 / 端点身份的偏差**计入闭合失败**并阻断部署；`warn` = 只进 `closure.warnings`（每条带 `[内容] ` 前缀）；`skip` = 不采集也不校验。⚠ 上游这个 commit 把默认值从 `warn` 切成了 **`fail`**（存量库的观察期已结束）⇒ 沿用旧 `.env` 里显式写着 `CLOSURE_CONTENT_STRICT=warn` 的部署**行为不变**，而**什么都没配**的部署从此会因为内容漂移而失败——这是预期的，报错文案会指名哪一类偏差（`Scene.scene_type 不一致=2（含缺失场景 2）` 之类）。应急降噪就显式配 `warn`，**别配 `skip`**（`skip` 连采集都不做，等于把眼睛闭上）。⚠ 绑成 **String** 且空串不写进 env 视图：未配置时该键整个缺席，core 才回落到 `fail`（台账 #235） |
| `deploy.closure-strict-leaf` | `CLOSURE_STRICT_LEAF` | 空 = **`fail`** | 同名 env（同上 commit）。只管 `FunctionLeaf` 计数：`fail`（默认）= 严格相等，**多写也算失败**；`warn` = 少写仍恒失败、多写只告警（`[FunctionLeaf] FunctionLeaf=<got>/<want>（CLOSURE_STRICT_LEAF=warn，未计入失败）`）。⚠ 与 `CLOSURE_CONTENT_STRICT` 是**两个独立开关**：内容级偏差的降噪用前者，叶子数量放宽用后者 |
| `deploy.hugegraph.clean-batch` | `HUGEGRAPH_CLEAN_BATCH` | 空 = **100**（代码默认值） | 同名 env（`hugegraph-backend.js:266` 的 `envInt`）。清理阶段单批删多少顶点。默认值经过两轮下调：上游 `935125f` 只把 compose / k8s / `.env.example` 里的**建议值**从 1000 改成 500（代码没动），`b840d5e` 才把**代码默认值**一路降到 **100**，Java 同步跟随（`01-module-mapping.md` §6）。⚠ **别调大**：HugeGraph 服务端 `evaluationTimeout=30s` 是硬上限，且同一 `graph_id` 留下的顶点越多 drop 越慢——实测（33k 顶点库）**100≈0.3s / 300≈29.5s / 500 直接超时并整批回滚**（表现为「删了但还在」，日志里是 `HG_HTTP_500` 或 task 失败）。批量小不用担心轮次不够：`4c13a11` 起 `dropVertices` 的轮次上限**按数据量自适应**（`ceil(initial / batch) + 20`），不再是静态 50 |
| `deploy.closure-hash-mode` | `CLOSURE_HASH_MODE` | 空 = **`warn`** | 同名 env（上游 commit `f07499e`；`tools/graph-backend/closure-hash.js` 的 `hashMode`）。**逐 ID 内容哈希**：`FunctionNode` / `Scene` / `SceneText` / 关系边四类各算一份摘要，与库内实际值逐个比对。`warn`（默认）= 偏差只进 `closure.warnings`（前缀 `[哈希] `）；`fail` = 计入闭合失败并阻断部署；`off` = **不采集也不校验**（连读回语句都不发）。⚠ 哈希字段取自 `PropertyRegistry.hashFields`，**系统字段与结构字段不进哈希**（否则 `updated_at` 每轮都漂）|
| `deploy.closure-id-set-mode` | `CLOSURE_ID_SET_MODE` | 空 = **`warn`** | 同名 env（同上 commit）。**ID 集合相等**校验，与哈希互补：哈希管「内容对不对」，这一类管「有没有多写 / 少写 ID」。三态同上（告警前缀 `[ID集合] `）|
| `deploy.closure-vector-scalars` | `CLOSURE_VECTOR_SCALARS` | 空 = **`warn`** | 同名 env（同上 commit；`tools/vector-store/milvus-store.js` 的 `reconcileScalars`）。**Milvus 标量逐 pk 比对**：库内标量与本轮期望标量不一致时，在 hugegraph 部署序列的新阶段 `reconcile`（前端标签「校准向量库标量」）里补写。Neo4j 增量部署也有同名 `reconcile` 阶段，但语义不同：校准 SceneText 的 `leaf_ref / scene_ref / title`（由 `SCENE_TEXT_REF_CYPHER` 条件更新，返回 `repaired` 计数），不再挂在 `vectors` 阶段。三态同上（告警前缀 `[向量库] `）。⚠ 只对**支持标量读写**的向量库生效（`VectorStore.supports(CAP_SCALARS)`），不支持时整类跳过 |
| `deploy.closure-vector-freshness` | `CLOSURE_VECTOR_FRESHNESS` | 空 = **`warn`** | 同名 env（同上 commit；`tools/graph-backend/vector-closure.js`）。**向量新鲜度抽样**：读回库内 `embedding` 与本轮目标向量算余弦，判定「库里那条向量是不是这一轮该写的版本」。语句是 `MATCH (t:SceneText {graph_id:$gid}) WHERE t.id IN $ids RETURN t.id AS id, t.embedding AS embedding`。三态同上（告警前缀 `[向量新鲜度] `）|
| `deploy.closure-props-mode` | `CLOSURE_PROPS_MODE` | 空 = **`warn`** | 同名 env（同上 commit）。**多余属性检测**：读回时带 `keys(n) AS __propKeys`，凡不在 `PropertyRegistry.allowedPropKeys` 登记表里的字段都算「多余」（历史迁移残留、别的系统写的字段）。三态同上（告警前缀 `[多余属性] `）|
| `deploy.graph-manifest-path` | `ORG_GRAPH_MANIFEST_PATH` | 空 = **`<工作目录>/data/deploy-manifests.json`** | 同名 env（同上 commit；`tools/graph-backend/deploy-manifest.js`）。**部署清单 L1 文件**的路径：记录「上一轮成功部署」无法从库内容反推的两类事实（模型 / 维度 / 方言指纹，以及上一轮确认成功的应有数量）。⚠ L2 是**目标库内的 `DeployMeta` 顶点**（权威，随库备份迁移），读取顺序 L2 → L1 → `manifest_missing`，写入顺序 L2 → L1（都在闭合 ok 之后）；**任意一层失败都不阻断部署**，最坏情况是下一轮读不到清单 ⇒ 保守地**全量重写一次向量**。⚠ Java 的默认路径以**进程工作目录**为基准（Node 是 `__dirname/../..`，`01-module-mapping.md` §6 偏离 ①）；该文件已进 `.gitignore` |
| `deploy.neo4j.{url,username,password,database}` | `NEO4J_DEPLOY_URL` / `_USER` / `_PASSWORD` / `_DATABASE` | 空 / `neo4j` / 空 / `neo4j` | 同名 env。**直连 URL 优先**，留空才回落 SSH 隧道。⚠ `url` 允许写 `bolt://…`（与 Node 的 `.env` 兼容），但批次 2C-2b-2b 起 Java 侧走 **HTTP tx 端点**，`Neo4jHttpDriver` 会把它重写成 `http://host:7474`；`database` 自 2C-2b-2b 起**真的被读**（拼 `/db/{db}/tx`），此前只是配置就位 |
| `deploy.neo4j.ssh.*` | `NEO4J_SSH_{HOST,PORT,USER,PASSWORD,KEY_FILE,LISTEN_PORT,FORWARD_HOST,FORWARD_PORT}` | 空 / `22` / `root` / 空 / 空 / **`17687`** / `127.0.0.1` / `7687` | `tools/neo4j-ssh-tunnel.js` 的 `readConfig()`。隧道**实现自批次 2C-2c 落地**（`SshTunnels` + `MinaSshTunnelTransport`）；`HOST` 与 `LISTEN_PORT` 自 2C-1 起就已参与 `GET /deploy-targets` 的 `available` 判定 |
| `deploy.neo4j.ssh.debug` | `NEO4J_SSH_DEBUG` | 空 | ⚠ **类型是 `String` 不是 `boolean`**：Node 的判据是 `=== 'true'` 严格相等，而 Spring 的宽松绑定会把 `yes` / `on` / `1` 也当成真，所以这里刻意保留原始文本再自己比（`" true "` 会 trim 后命中）。三条通道里**只有 Neo4j 有这个开关**（`SshTunnels.Descriptor.debugEnvKey()`，另两条为 `null` ⇒ 恒 false） |
| `deploy.hugegraph.{url,graph,graphspace,username,password}` | `HUGEGRAPH_DEPLOY_URL` / `_GRAPH` / `_GRAPHSPACE` / `_USER` / `_PASSWORD` | 空 / `hugegraph` / `DEFAULT` / 空 / 空 | 同名 env |
| `deploy.hugegraph.api-style` | `HUGEGRAPH_API_STYLE` | `legacy` | 同名 env。**只有字面量 `graphspace` 有特殊含义**（REST 前缀变成 `/graphspaces/<gs>/graphs/<g>`），其余任何值一律按 `legacy` 处理（`/graphs/<g>`）——这是 `HugeGraphClient` 的 `apiStyle === 'graphspace' ? … : 'legacy'` 判定，不是枚举校验 |
| `HUGEGRAPH_BATCH_VERTICES` / `HUGEGRAPH_BATCH_EDGES` | 同名 env | `300` / `300` | **由 core 的 `envInt` 直接读取**（`HugeGraphBackend`），不经 Spring 配置键。原 `deploy.hugegraph.{batch,batch-vertices,batch-edges,max-batch}` 四个键无任何消费方，已移除；`HugeGraphClient` 的 `maxBatch` 取 core 常量 `MAX_BATCH`（`Math.min(Number(x) \|\| 500, 500)`，**不夹下界**，与 Node 一致，见 `03-parity-testing.md` §7 #107） |
| `deploy.hugegraph.ssh.*` | `HUGEGRAPH_SSH_*`（同上八个） | … / **`18080`** / `127.0.0.1` / `8080` | `tools/hugegraph-ssh-tunnel.js` |
| `deploy.milvus.{url,collection,db-name,index-type,metric,dimension}` | `MILVUS_URL` / `_COLLECTION` / `_DB` / `_INDEX` / `_METRIC` / `_DIM` | 空 / `graph_scene_text` / 空 / `HNSW` / `COSINE` / `1024` | 同名 env |
| `deploy.milvus.{upsert-batch,prune-batch}` | `MILVUS_UPSERT_BATCH` / `MILVUS_PRUNE_BATCH` | **`500`** / **`500`** | 同名 env。`upsert-batch` 的默认值批次 2C-1 从骨架期的 100 **修正为 500**（对齐 Node 的 `Number(x) \|\| 500`，`03-parity-testing.md` §7 #93） |
| `deploy.milvus.{token,username,password}` | `MILVUS_TOKEN` / **`MILVUS_USER`** / `MILVUS_PASSWORD` | 空 / 空 / 空 | ⚠ `username` 绑的是 **`MILVUS_USER`** 而不是 `MILVUS_USERNAME`——与 Node 逐字一致，改名会让既有 `.env` 失效 |
| `deploy.milvus.ssh.*` | `MILVUS_SSH_*`（同上八个） | … / **`19531`** / `127.0.0.1` / `19530` | `tools/milvus-ssh-tunnel.js` |
| `vector-qa.data-dir` | `VECTOR_QA_DATA_DIR` | 空（⇒ `<data-dir>/vector-qa/tasks`） | `tools/vector-qa/store.js:20` 的同名 env（批次 **V7** 开成配置口）。留空即与 Node 落在同一份数据目录上；⚠ **共用目录 ≠ 可以双跑**——两侧的 `prune` 会互删对方的过期任务目录（§6.2、`05-vector-qa-migration-plan.md` §10.2） |
| `vector-qa.worker.jvm-args` | `VECTOR_QA_WORKER_JVM_ARGS` | `-Xshare:auto -XX:TieredStopAtLevel=1` | **Node 侧没有对应物**（`spawn(process.execPath, …)` 不吃 JVM 参数）。缺省是压子进程启动时间：Spring 的 CDS 归档 + 只跑 C1 编译。⚠ **缺省串里没有 `-Xmx`**，要限子进程堆就得自己把整串写全（覆盖是**整串替换**、不是追加） |
| `vector-qa.worker.kill-wait-millis` | `VECTOR_QA_KILL_WAIT_MILLIS` | `5000` | `routes/vector-qa.js:32` 的 `KILL_WAIT_MS`：取消 = SIGTERM → 等这么久 → SIGKILL（批次 **V7** 开成配置口，V6 只有构造器缺省） |
| `server.port` | `PORT` | `3000` | 同名 env |

`deploy.*` 自批次 2C-1 起**真的被读**了：`GET /deploy-targets` 是这些配置的纯投影，
上表每个默认值都被 `DeployTargetsEndpointTest` 逐字节钉住（17 组环境变量组合 + 一条
「`new GraphBuilderProperties()` == 什么都没配」的断言），改 yml 默认值会立刻红。
批次 2C-2c 之后这批配置**还被写路径读**：`SshTunnels` 的三张 `readConfig()` 表、
`ServerBaselineReader` 的 HugeGraph / Milvus 地址、`GraphBackends` 与 `VectorStores` 的 env 视图
全部指向它。其中「六个入参里只有 `url` 没有 `|| ''` 兜底」这类细节也逐字保留——未配置时
该键**整个缺席**而不是空串（`03-parity-testing.md` §7 #122），宿主自己写 env 视图时别顺手补空串。
`builder-agent.*` **已随台账 #297 整项删除**（`GraphBuilderProperties.BuilderAgent`、
`BUILDER_AGENT_URL`、yml 中的 `builder-agent:` 段都不再存在）。SSE 审核流改为
`POST /api/org-graph/audit-stream`，**不读**任何代理地址——审核是本地算的，只有模型出网走
`LlmClient`。宿主若仍保留 `BUILDER_AGENT_URL` 环境变量，它会被忽略，不会报错，也不会转发。

> ⚠⚠ **`NEO4J_SSH_FORWARD_PORT` 必须配 `7474`，不是 Node 默认的 `7687`**
> （批次 2C-2b-2b 起）。Java 侧按 `00-migration-plan.md` §2.2 的既定选型**不引
> `neo4j-driver`**，Neo4j 通道走 HTTP transactional API：`Neo4jHttpDriver` 会把
> `bolt://host:7687` / `neo4j://host` 重写成 `http://host:7474`（`bolt+s://` / `neo4j+ssc://`
> → `https://host:7474`），`http(s)://` 形式的地址则原样透传。
> **沿用 Node 那份 `.env` 直接上线的后果**：隧道会在 `127.0.0.1:17687 → 远端 7687` 上建好，
> 而 Java 去连的是 `http://127.0.0.1:7474`——**没人听**，部署在 `connecting` 之后失败，
> 报错是连接类错误，看日志很难联想到「端口该改」。
> 两种修法任选：① 把 `NEO4J_SSH_FORWARD_PORT` 改成 `7474`（隧道直连远端的 HTTP 端口）；
> ② 配 `NEO4J_DEPLOY_URL=http(s)://<可达地址>:7474` 走直连，整条路径不碰隧道。
> `Neo4jHttpDriver` 在做这次重写时会打一条 WARNING 明说，日志里搜 `已重写为 HTTP 通道` 即可确认。
> 宿主若必须保留 Bolt（例如平台已有连接池），注入自己的 `Neo4jDriver.Factory`（§4），
> 那条路径下 `7687` 才是对的。

> ⚠ **非数字的端口 / 批量**：Node 是 `Number('abc') || 默认`，静默回落；Java 的 `int` 绑定会在
> **Spring 启动阶段**直接失败（`Failed to bind properties`）。可观察的回落结果一致，
> 但暴露时机不同——写错配置时 Java 起不来而不是悄悄用默认值。这是登记在案的刻意偏离
> （`03-parity-testing.md` §7 #92）。值为 `0` 时两侧都回落默认（JS 的 `0` 也是 falsy）。

## 8. 冒烟清单

并入后按顺序验证，任一项不过就不要放流量：

```bash
BASE=http://127.0.0.1:3000/api/org-graph

# ① 健康检查（裸响应，不套 {success,data}）
curl -s http://127.0.0.1:3000/healthz | jq .           # {"ok":true,"service":"graph-builder","time":"…"}

# ② 模板库（验证数据目录挂对了 + zh-CN 排序 + 字段名）
curl -s $BASE/templates | jq '.data.templates[0] | keys'
#   期望: ["defaultLayout","description","edgeTypeCount","file","key","name","nodeTypeCount","templateId","version"]

# ③ 资产列表（验证注册表可读）
curl -s $BASE/assets | jq '.data | length'

# ④ 状态与加载（验证 manifest / 版本链 / 草稿）
curl -s "$BASE/status?asset=ccb-intent" | jq '.data | {assetId, activeVersion, hasDraft}'
curl -s "$BASE/load?asset=ccb-intent"   | jq '.data.document.nodes | length'

# ⑤ 校验（验证两关校验器 + 真实模板）。响应形状是 {valid, validation:{asset,template}}
curl -s "$BASE/load?asset=ccb-intent" | jq '{document:.data.document}' > /tmp/doc.json
curl -s -X POST "$BASE/validate?asset=ccb-intent" -H 'Content-Type: application/json' \
     --data-binary @/tmp/doc.json \
     | jq '.data | {valid,
                    asset: .validation.asset.valid,
                    templateErrors: (.validation.template.errors|length),
                    templateWarnings: (.validation.template.warnings|length)}'
#   期望（ccb-intent v1）: valid=true, asset=true, templateErrors=0, templateWarnings=372

# ⑥ 质量扫描（验证规则注册表 + 评分 + 摘要）
curl -s -X POST "$BASE/quality/scan?asset=ccb-intent" -H 'Content-Type: application/json' \
     -d '{}' | jq '.data | {semanticDigest, score: .score.overall, grade: .score.grade}'
#   期望 semanticDigest = sha256:edff564e19329919ccc92254f7913f42a2ae85296b7e095cf9b76bd63a2a0371

# ⑦ 内容浏览（Phase 1.5，只读）：分页 / 类型分布 / 实体详情 / 版本对比
curl -s "$BASE/assets/ccb-intent/content?limit=5&offset=0" \
     | jq '.data | {total, matched, typeCounts, offset, limit, returned: (.nodes|length)}'
NODE=$(curl -s "$BASE/load?asset=ccb-intent" | jq -r '.data.document.nodes[0].id')
curl -s "$BASE/assets/ccb-intent/entities/$NODE" \
     | jq '.data | {node: .node.id, degree, edges: (.edges|length), neighbors: (.neighbors|length)}'
curl -s "$BASE/assets/ccb-intent/diff?from=org-graph-v1&to=org-graph-v2" | jq '.data.summary'
#   from/to 换成该资产真实存在的两个版本；缺参数应得 400 ORG_GRAPH_DIFF_PARAMS

# ⑦w 资产维护（Phase 1.5，写侧）：会真的改注册表与 manifest，**只在一次性资产上跑**
ASSET=smoke-$(date +%s); KEY=$(curl -s "$BASE/templates" | jq -r '.data.templates[0].key')
curl -s -X POST "$BASE/assets" -H 'Content-Type: application/json' \
     -d "{\"assetId\":\"$ASSET\",\"name\":\"冒烟资产\",\"templateKey\":\"$KEY\"}" \
     | jq '.data'                                        # {assetId,name,created:true}
curl -s -X PATCH "$BASE/assets/$ASSET" -H 'Content-Type: application/json' \
     -d '{"description":"冒烟"}' | jq '.data'            # {assetId,updated:true}
curl -s -X DELETE "$BASE/assets/$ASSET/draft" | jq '.data'   # {assetId,discarded:true,hadDraft:false}
curl -s -X DELETE "$BASE/assets/$ASSET" | jq '.data'         # {assetId,deleted:true}
#   错误分支抽查：不存在的资产 404 ASSET_NOT_FOUND、active 版本删除 400 VERSION_ACTIVE

# ⑧ 增强提议与审核工作台（Phase 2 批次 2B-1）：会写 quality/{proposals,reviews}/*.json
curl -s -X POST "$BASE/enhance/proposals?asset=ccb-intent" -H 'Content-Type: application/json' \
     -d '{"operator":"smoke"}' \
     | jq '.data | {hasProposalId: (.proposalId|type=="string"), reviewId, llm, findings, proposals: (.proposals|length)}'
#   llm 期望 {available:false,calls:0,failed:0}（没接网关时提议全部来自确定性规则）
#   这一组只写 quality/{proposals,reviews}/*.json，不动草稿与 manifest，可反复跑
curl -s "$BASE/reviews?asset=ccb-intent" | jq '.data.reviews[0] | {reviewId, scanId, stats, bytes}'
RID=$(curl -s "$BASE/reviews?asset=ccb-intent" | jq -r '.data.reviews[0].reviewId')
curl -s "$BASE/review-session?asset=ccb-intent&reviewId=$RID" \
     | jq '.data | {schema, operator, items: (.items|length), stats}'
curl -s -X POST "$BASE/reviews/decide?asset=ccb-intent" -H 'Content-Type: application/json' \
     -d "{\"reviewId\":\"$RID\",\"operator\":\"smoke\",\"decisions\":[]}" \
     | jq '.data | {reviewId, updated, ignored: (.ignored|length), stats}'
#   decisions 传空数组是「零改动探针」：期望 200 + updated=0，不改写会话内容（只刷 updatedAt）
#   错误分支抽查：缺 reviewId → 400 REVIEW_ID_REQUIRED；不存在的会话 → 404 REVIEW_NOT_FOUND

# ⑨ 采纳与应用（Phase 2 批次 2B-2）：⚠ 会覆盖草稿与草稿源表并归档旧稿，**只在一次性资产上跑**
#   先跑「零副作用探针」：save:false 且不带 decisions ⇒ 全程只读，盘上一个字节都不改
curl -s -X POST "$BASE/reviews/apply?asset=ccb-intent" -H 'Content-Type: application/json' \
     -d "{\"reviewId\":\"$RID\",\"save\":false}" \
     | jq '.data | {saved, summary, applied: (.applied|length), recheck: (.recheck|type), hasModelDigest: (has("modelDigest"))}'
#   期望 saved=false、summary.total 与 ⑧ 的会话条目数一致、hasModelDigest=true
#   （modelDigest 只在 saved=false 时出现，是键序契约的一部分，见 02-api-contract.md §2.5）
#   真要验证落盘请换一次性资产并显式带 decisions；注意带 decisions 时**即使 save:false 也会
#   改写 quality/reviews/<id>.json**（Node 的 decideReview 恒 save:true），并非完全只读
#   ⚠ **批次 3D-1b 的一条升级提示**（不是回归）：`normalize` 的 `pending` 口径本轮**修正**成
#     与 Node 一致（不再给已存在的 pending 补 schema / batchId，且数组整体透传）⇒
#     `pendingDigest = sha256(stableStringify(pending))` 的算法输入变了。
#     **升级前由 Java 侧落盘的旧草稿**，其 `pendingDigest` 与升级后算出的不同，
#     而 apply 用 `pendingDigest` / `canonicalDigest` 判 `sourceChanged` ⇒
#     第一次 apply 可能多报一次 sourceChanged。重新 parse-document / save 一次即自愈。
#     判据：升级后由 Java 侧新写的草稿不会再出现这个现象（两侧摘要一致）。
#   错误分支抽查：缺 reviewId → 400 REVIEW_ID_REQUIRED；不存在的会话 → 404 REVIEW_NOT_FOUND；
#     scope:"version" → 400 QUALITY_DRAFT_ONLY（在会话查到之后才判）；
#     reviewId:"  "（纯空白）→ 500 ORG_GRAPH_ERROR「loadReview 需要 reviewsDir 与 reviewId」

# ⑩ 501 出口（验证未移植端点没有伪装成功）
#   ⚠ **批次 3E-1 之后全工程无条件 501 已归零** ⇒ 这条探针**没有目标了**，改由 ⑩l 验证
#     node-review 的**专有外壳**（裸 {"error":"…"} + 带空格的 Content-Type）。
#     只剩 server/service/DocumentParseService.java:102 一处**条件性** 501（宿主排除
#     POI / PDFBox 时才触发），**不要拿它做灰度回退**。
#   批次 2D-1 交付后文档解析 3 个端点已不再是 501，批次 2D-2 交付后**条件性 501 也归零**，
#   批次 2C-1 交付后 /deploy-targets 与 /deploy-progress 也不再是 501（改由 ⑩c 验证 200），
#   批次 2C-2c 交付后 /deploy-preview 与 /deploy-graph 同样落地（改由 ⑩d 验证），
#   批次 3B-1 交付后 /fill-gaps 与 /resolve-entities 也落地（改由 ⑩f 验证），
#   批次 3B-2 的 /audit 与批次 3C-1 的 /eval-dataset 曾落地（原 ⑩g / ⑩h 验证），
#     两个端点已下线 ⇒ 对应两节探针与错误分支一并删除；审核能力改由 ⑩m 的 /audit-stream 验证，
#   批次 3D-1a 交付后 /extract-progress 也落地（改由 ⑩j 验证），
#   批次 3D-3 交付后 /extract 也落地（改由 ⑩k 验证），
#   **批次 3E-1 交付后 /api/graph-builder/tools/node-review 也落地（改由 ⑩l 验证），
#   批次 3E-2 交付后 SSE 审核流也落地（台账 #297 起路径为 /api/org-graph/audit-stream）
#   （改由 ⑩m 验证）⇒ 全工程无条件 501 归零**。
#   ⑩b 验证三条二进制通道的 200。这些探针都不碰存储，可以反复跑

# ⑩a 文档解析与源表导出（Phase 2 批次 2D-1）：三个端点全无写副作用，可反复跑
printf '第一行,第二行\n第三行,第四行\n' > /tmp/smoke.csv
B64=$(base64 -w0 /tmp/smoke.csv)
curl -s -X POST "$BASE/parse-document" -H 'Content-Type: application/json' \
     -d "{\"fileName\":\"smoke.csv\",\"base64\":\"$B64\"}" \
     | jq '.data | {fileName, format, totalLength, truncated, maxChars, sheets, preview}'
#   csv 不在二进制白名单（docx/pdf/xlsx/xls）里 ⇒ 期望 400 ORG_GRAPH_PARSE_UNSUPPORTED，
#   不是 200：base64 优先于 content，扩展名决定通道
curl -s -X POST "$BASE/parse-document" -H 'Content-Type: application/json' \
     -d '{"fileName":"smoke.txt","content":"客户可以在手机银行上查询账户余额并办理转账。"}' \
     | jq '.data | {fileName, format, totalLength, truncated, maxChars, sheets, preview}'
#   期望 format="text"、sheets=null（键存在但为 null，不是空数组）、truncated=false
curl -s -X POST "$BASE/document-triage?asset=ccb-intent" -H 'Content-Type: application/json' \
     -d '{"text":"客户可以在手机银行上查询账户余额并办理转账。\n理财经理负责推荐稳健型理财产品。"}' \
     | jq '.data | {profile: .profile.chars, structure, relevance, plan, mode: .recommendation.mode}'
#   期望 5 键齐全、structure=null（没传 sheets）、plan={blocks,estSeconds,llmCalls}；
#   没接网关时 relevance 是 fail-open 的降级形状，recommendation.mode 仍是 "extract"（不阻塞）
curl -s -D /tmp/h.txt -o /tmp/out.xlsx -X POST "$BASE/source-model/export?asset=ccb-intent" \
     -H 'Content-Type: application/json' -d '{}' && grep -iE 'content-(type|disposition)|x-source' /tmp/h.txt
#   ⚠ 响应是**裸二进制**，不套 {success,data}。期望 4 个头：
#     Content-Type: application/vnd.openxmlformats-officedocument.spreadsheetml.sheet
#     Content-Disposition: attachment; filename*=UTF-8''ccb-intent-source.xlsx
#     X-Source-Scope: draft        X-Source-Digest: sha256%3A…
#   中文文件名会百分号编码（导出名.xlsx → %E5%AF%BC%E5%87%BA%E5%90%8D.xlsx）。
#   验证内容请读回 AOA（unzip -p /tmp/out.xlsx xl/worksheets/sheet1.xml），**不要**比字节：
#   xlsx 是 zip 容器，与 Node 的 SheetJS 产物注定不逐字节相同，对拍口径是读回后每格相同
#   错误分支抽查：scope:"version" + manifest 里没有的版本名 → 404 SOURCE_MODEL_NOT_FOUND
#     （不是 VERSION_NOT_FOUND）；version:"../evil" → 400 VERSION_INVALID；
#     无源表且无草稿的资产 → 404 SOURCE_MODEL_NOT_FOUND；缺 fileName → 400 PARSE_NAME_REQUIRED

# ⑩b 二进制解码通道（Phase 2 批次 2D-2）：三个默认适配器都在 fat jar 里，期望全部 200
#   夹具可直接用工程里那份：cd graph-builder-java/graph-builder-server/src/test/resources/fixtures
curl -s -X POST "$BASE/parse-document" -H 'Content-Type: application/json' \
     -d "{\"fileName\":\"sample-tree.xlsx\",\"base64\":\"$(base64 -w0 sample-tree.xlsx)\"}" \
     | jq '.data | {format, totalLength, truncated, maxChars, sheetCount: (.sheets|length), head: .sheets[0].headers}'
#   期望 format="xlsx"、truncated=false（xlsx / xls **永不截断**）、sheets 每张表一项
#   （{name,headers,rows,data,dataTruncated}）；text 是 '## Sheet: <名>\n' + CSV 用 \n\n 拼接。
#   .xls 也报 format="xlsx"（Node 原样行为，不是笔误）
curl -s -X POST "$BASE/parse-document" -H 'Content-Type: application/json' \
     -d "{\"fileName\":\"sample.docx\",\"base64\":\"$(base64 -w0 sample.docx)\"}" \
     | jq '.data | {format, totalLength, sheets, preview}'
#   期望 format="docx"、sheets=null（键存在但为 null）。空段落会留下**连续四个 \n**：
#   二进制通道不过 cleanTextContent，Node 侧同样如此
curl -s -X POST "$BASE/parse-document" -H 'Content-Type: application/json' \
     -d "{\"fileName\":\"sample.pdf\",\"base64\":\"$(base64 -w0 sample.pdf)\"}" \
     | jq '.data | {format, totalLength, preview}'
#   期望 format="pdf" + 200。⚠ 这一条 Java 与 Node **刻意不一致**：Node 侧 pdf-parse 已升到 2.x
#   而路由仍按 1.x 调用，任何 pdf 都恒 500（03-parity-testing.md §7 #69）。别把它当回归
#   错误分支抽查：扫描件（有页面、无文本，sample-scan.pdf）→ 422 ORG_GRAPH_PARSE_NO_TEXT；
#     截断的 ZIP / 非 PDF 字节 → 500 ORG_GRAPH_ERROR（message 是底层库自己的措辞，两侧不逐字对齐）；
#     base64 解码后为零字节 → 400 PARSE_EMPTY（校验顺序在解码能力判定之前）
#   若宿主排除了 POI / PDFBox：对应扩展名退回 501 ORG_GRAPH_NOT_PORTED（消息点名该扩展名），
#     服务照常启动，文本通道与另外两个文档端点不受影响。这条退避路径由
#     DocumentExtractorConfigurationTest（5 例，FilteredClassLoader）守护，不必手工验证

# ⑩c 部署目标与进度（Phase 2 批次 2C-1）：两个端点都只读，不碰图库、不碰存储，可反复跑
curl -s "$BASE/deploy-targets" | jq '.data.targets'
#   期望恒为两条、顺序固定：
#     [{id:"remote",   label:"远程 Neo4j",            backend:"neo4j",     vector:"neo4j-native", available:…},
#      {id:"hg-remote",label:"远程 HugeGraph + Milvus",backend:"hugegraph", vector:"milvus",       available:…}]
#   available 由配置决定：什么都没配时两条都是 false。配了 NEO4J_DEPLOY_URL（或只配
#   NEO4J_SSH_HOST）→ remote 变 true；hg-remote 要 HUGEGRAPH 与 MILVUS **两侧**都有地址。
#   ⚠ 响应里**不该出现任何凭据**：curl -s "$BASE/deploy-targets" | grep -Ei 'password|token|://'
#   应无输出（2C-1 起 available:true 只表示「配置就绪」，真正建连在 POST /deploy-graph，随 2C-2）
curl -s "$BASE/deploy-progress?asset=ccb-intent" | jq '.data'
#   期望 {"status":"idle","asset":"ccb-intent","deployId":""}——**200 而不是 404**：
#   「没有进行中的部署」是正常状态。进度表是进程内存，重启即失，所以刚启动时恒为 idle
curl -s -o /dev/null -w '%{http_code}\n' "$BASE/deploy-progress"                       # 期望 400
curl -s "$BASE/deploy-progress" | jq '.error'      # {code:"ORG_GRAPH_ASSET_REQUIRED",message:"缺少 asset 参数"}
#   错误分支抽查：?asset=（空串）→ 400；?asset=%20%20（纯空白）→ **200** 且原样回显
#     "asset":"  "（JS 的 `x || ''` 语义：纯空白是真值，不 trim）；
#     ?asset=x&deployId=deploy-nope → 200 idle（查不到不是错误）
#   ⚠ 多副本部署时本端点必须与 POST /deploy-graph **粘性路由到同一实例**（进度表在进程内存），
#     否则轮询会随机拿到 idle。灰度分组见 00-migration-plan.md §5.1 的 B4 组

# ⑩d 部署写路径（Phase 2 批次 2C-2c + 2C-2b-2b）：preview 只读可反复跑；POST ⚠ 会真写图库与向量库，
#   **只在一次性 graph_id 上跑**（SCENE_VECTOR_GRAPH_ID 指到测试库，或用一个临时资产）
curl -s "$BASE/deploy-preview?asset=ccb-intent" | jq '.data | {asset, version, activeVersion, note}'
curl -s "$BASE/deploy-preview?asset=ccb-intent" | jq '.data.targets["hg-remote"]'
#   data 键序固定 {asset, version, activeVersion, targets, note}；**targets 是对象不是数组**，
#   按 target id 取。每个目标两种形状：读到基线 {baseline:"服务器实际数据", deployedAt?, lastMode?,
#   diff, hints[], manifest, content}；读不到 {baseline:null, hint, diff:null}。diff 三块 nodes/edges/vectors，
#   比率是 0–1 小数，hints[] 才是给人看的百分比文案
#   ⚠ 上游 commit f07499e 之后 diff.summary.vectors 的键变多（键序固定）：
#     total, added, changed, textChanged, metaChanged, removed, unchanged, pending,
#     rewriteAll, rewriteReason, needEmbedding, changeRate
#     ——向量差异拆成四态，changed 保留旧口径（= textChanged + metaChanged）；
#     needEmbedding 只算 added + textChanged（metaChanged 复用已有向量、只补写标量）
#   读不到基线**不是错误**：库为空 / 连接失败 / 目标未配置都走这条，响应仍 200，
#   hint = "服务器上读不到该 graph_id 的数据（库为空或连接失败）；增量没有对比起点，只能走全量"
curl -s "$BASE/deploy-preview?asset=ccb-intent&targets=hg-remote" \
     | jq '.data.targets | keys, .["hg-remote"].diff.summary'
#   预演**不校验目标可用性**：?targets=nope 也照常出现在响应里，只是基线为 null（刻意不做 400）
#   内容体检（上游 commit 7b1d6c1）：diff 只比文档语义，content 才看得出库里的标题 / Scene 字段 /
#   SceneText 文本 / HAS_SCENE 端点是否已经漂了。**建议每次真部署前先跑这一条**——
#   CLOSURE_CONTENT_STRICT 默认已是 fail，库里已有漂移时部署会直接失败，先在预演里看清楚是哪一类
curl -s "$BASE/deploy-preview?asset=ccb-intent" \
     | jq '.data.targets | to_entries[] | {target: .key, ok: .value.content.ok,
                                        failures: .value.content.failures,
                                        samples: .value.content.samples}'
#   content = null 表示「基线读不到」或「内容期望构建失败」（后者会有一条 warn：
#     预演：目标版本内容期望构建失败，本次跳过内容体检）——**预演绝不因体检算不出来而 500**。
#   失败文案是中文运维串：Scene.scene_type 不一致=2（含缺失场景 2）/
#     SceneText.text 不一致=1，缺失=0，多余=0 / HAS_SCENE 边缺失=1 /
#     FunctionNode.title 不一致：库内 5 / 期望 4；缺失 "…"；多出 "…"
#   ⚠ 预演的 content **不阻断**（ok:false 也照样 200）；CLOSURE_CONTENT_STRICT 只管真部署的闭合校验
#   部署清单预判（上游 commit f07499e）：manifest 说明「这次增量会不会被迫整表重写向量」。
#   键序 source, embeddingKey, model, dim[, rewriteAll, rewriteReason]；读不到清单时整个键是 null
curl -s "$BASE/deploy-preview?asset=ccb-intent" \
     | jq '.data.targets | to_entries[] | {target: .key, manifest: .value.manifest}'
#   source ∈ graph（L2 图库 DeployMeta 顶点）| file（L1 data/deploy-manifests.json）| missing。
#   ⚠ **预演阶段没有目标库连接，只能读 L1** ⇒ 真部署时 source 可能是 graph 而预演是 file，属正常。
#   rewriteAll:true 时看 rewriteReason：embedding_changed（模型/维度/端点变了）·
#     manifest_missing（缺清单）· manifest_invalid（清单不可用）· baseline_untrusted（基线数量对不上）
#     ——前三种「跑一次全量对齐」即可收敛；baseline_untrusted 要先查边数口径
#     （清单只数层级边 + same_as + confusable_with，HAS_SCENE 锚定边不计，上游 commit e8b640e）
#   ⚠ 清单读取失败**不阻断预演**（只记一条 warn：预演：部署清单读取失败，本次跳过向量重写提示）
#   错误分支抽查：?asset=nope → 404 ORG_GRAPH_ASSET_NOT_FOUND；未发布过的资产 →
#     404 ORG_GRAPH_NO_PUBLISHED_VERSION「该资产尚无已发布版本，无可同步内容」；
#     ?version=manifest 里没有的名字 → 404 ORG_GRAPH_VERSION_NOT_FOUND；
#     版本条目在但文件丢了 → 500 ORG_GRAPH_VERSION_FILE_MISSING（**仅竞态可达**，
#     启动时的 reconcileManifests 会先把它剔掉）
DEPLOY_ID=$(curl -s -X POST "$BASE/deploy-graph?asset=ccb-intent" \
     -H 'Content-Type: application/json' -d '{"targets":["hg-remote"],"mode":"incremental"}' \
     | jq -r '.data.deployId')
echo "$DEPLOY_ID"
#   ⚠ **同步返回、后台收敛**：立即回 {status:"started", deployId:"deploy-…"}，真正的
#   「素材向量化 → 逐目标导入」在守护线程池 graph-deploy-N 上跑。
#   响应 data 键序 status, deployId, asset, version, graphId, targets, mode, baselines；
#   graphId = SCENE_VECTOR_GRAPH_ID（trim）|| 资产解析出的 graphId
curl -s "$BASE/deploy-progress?asset=ccb-intent&deployId=$DEPLOY_ID" \
     | jq '.data | {status, error, steps: (.steps|length), targets: (.targets|keys)}'
#   轮询到 status:"ok" 或 "failed"；步骤计划（hugegraph **十阶段** / neo4j **九阶段**，
#   mode:full 时各自滤掉 diff（hugegraph 另滤 reconcile）⇒ 八 / 八）与事件流见 02-api-contract.md §2.7.4。
#   失败**不体现在 POST 的响应码上**（仍是 200 started），落在进度表 status:"failed" 与审计
#   results 里；deployedVersions **只写 status=='ok' 的目标**
#   错误分支抽查：mode:"full2" → 400 ORG_GRAPH_DEPLOY_MODE_INVALID「mode 只能是 full 或 incremental」
#     （大小写不敏感且 trim）；targets:[] → 400 ORG_GRAPH_DEPLOY_TARGETS_REQUIRED；
#     targets:"remote"（字符串而非数组）→ **按缺失处理**，回落 remote,hg-remote；
#     所选目标一个都没配 → 400 ORG_GRAPH_DEPLOY_NO_TARGET；隧道建不起来 →
#     502 ORG_GRAPH_DEPLOY_{,HUGEGRAPH_,MILVUS_}TUNNEL_FAILED「SSH 隧道建立失败: <原因>」
#     （三个通道各有自己的错误码与前缀，隧道失败**不静默降级**）
#   ✅ Neo4j 通道自批次 2C-2b-2b 起完整可用（写入主体 + 服务器基线回读），带
#     targets:["remote"] 走 Neo4jBackend.deployDocument，增量步骤计划是
#     diff → connecting → cleaning → indexing → vectors → vectorIndex → tree → sceneMeta →
#     reconcile → closure（与 hg-remote 的十步 diff → connecting → schema → cleaning →
#     vertices → edges → vectors → prune → reconcile → closure 不同序；mode=full 时两边都
#     不列出 diff / reconcile。Neo4j 的 reconcile 是「场景文本引用校准」，HugeGraph 的是
#     「校准向量库标量」，见 02-api-contract.md §2.7.4）
#   ⚠⚠ 上 Neo4j 之前先确认 NEO4J_SSH_FORWARD_PORT=**7474**（不是 Node 默认的 7687）：
#     Java 走 HTTP tx 端点，bolt://host:7687 会被重写成 http://host:7474（§7 的醒目告警）。
#     抽查：日志里搜「已重写为 HTTP 通道」；或先跑 preview 看 targets["remote"].baseline
#     是不是 null（连不上时恒 null，且**不是错误**）
#   ⚠ 仍要真连库验收的两件事（沙箱禁 socket，对拍照不到）：HTTP tx 在集群路由 / 反代子路径
#     下的行为，以及超大事务的服务端内存限制（readPaged 分页与 runBatches 分批就是为它准备的）

# ⑩e 模型通道自检（原「离线模型通道」这一条已随内网信封模块删除，见 §7 与 `01-module-mapping.md` 顶部那段清单）
curl -s http://127.0.0.1:3000/healthz | jq 'keys'
#   期望**恒三键** ["ok","service","time"]——原 `MODEL_MODE=offline` 才追加的 `models` 节点已消失。
#   ⚠ 还在读 `.models.chat.enabled` / `.models.problems` 的探针与巡检脚本必须改，
#     否则「离线通道掉了」这种告警会静默失效（键不存在 ≠ 通道异常）
#   私有接口（原来那条 `MODEL_MODE=offline` 的路径）现在没有配置开关，判据是**装配面 + 真打一次**：
#     ① 上下文里那三个 Bean 到底是谁：`LlmClient`（chat）、`EmbeddingClient` + `EmbeddingRoute`
#        伪路由（向量化）、`GraphExtractor.LlmCall`（`/extract` 的出网层）——四个都该是对接方的实现类，
#        少一个就少一条链路（`LlmCall` 缺席 = `/extract` 仍打公网，`EmbeddingRoute` 缺席 = 回落 SiliconFlow）；
#     ② 真打一次 `/api/org-graph/fill-gaps`：503 `LLM_UNAVAILABLE` = `LlmClient` 接缝没生效
#        （或伪 `LlmRoute` 的 `apiKey` 为空），模型正常回包 = 生效；
#     ③ 真跑一次带向量化的 `/api/org-graph/deploy-graph`：报「未配置语义向量模型（QWEN_KEY）」
#        = 伪 `EmbeddingRoute` 没注册或 `apiKey` 为空
#   公网路径的验收见 ⑩b / ⑩c；离线机出不了网时公网链必然 503，这是**故意的**：
#   配过 `MODEL_MODE=offline` 的旧部署升级后不会再走内网：公网出口缺失时表现为调用期
#   503 `LLM_UNAVAILABLE`「未配置 LLM API Key」——启动**不**报错，未知属性被 Spring 忽略

# ⑩f 建图输入两端点（Phase 3 批次 3B-1）：**都不落盘**（产物只回给调用方），可反复跑。
#   /resolve-entities **零模型调用**，不接网关也能完整验证；/fill-gaps 需要模型，
#   没接时期望 503 ORG_GRAPH_LLM_UNAVAILABLE（⚠ 不是 501，网关的 501 回退兜底对它不生效）
cat > /tmp/qt-doc.json <<'JSON'
{"asset":"ccb-intent","document":{"document_id":"smoke","nodes":[
  {"id":"n1","type":"LEAF","properties":{"title":"余额查询","description":"待补充"}},
  {"id":"n2","type":"LEAF","properties":{"title":"余额查询。","description":"查询账户余额"}},
  {"id":"n3","type":"LEAF_INTENT","properties":{"title":"类型漂移"}}],
 "edges":[{"id":"e-1","type":"has_child","source":"n1","target":"n2"}]}}
JSON

curl -s -X POST "$BASE/resolve-entities" -H 'Content-Type: application/json' \
     --data-binary @/tmp/qt-doc.json \
     | jq '.data | {keys: keys_unsorted, merges, stats, warnings}'
#   期望 keys 恰为 ["document","merges","stats","warnings"]（**顺序即契约**）。
#   n1 / n2 归一后同名同类型（尾句号被剥掉）⇒ merges 恰 1 条：
#     {keptId:"n1", keptName:"余额查询", droppedId:"n2", droppedName:"余额查询。", type:"LEAF"}
#     ⚠ keptName 是**合并之后**才算的；kept 的 description 仍是 "待补充"——合并只在
#       kept 那一侧为 undefined/null/空白时才搬值，"待补充" 不是空白
#   stats 期望 {groups:1, mergedNodes:1, movedEdges:1, droppedEdges:1}：那条 has_child 边
#     被重定向到 n1（movedEdges++）后成了自环被丢弃（droppedEdges++）——**两个计数都加**，
#     因为 movedEdges 在丢弃判定**之前**计数。document.nodes 剩 n1+n3、edges 为空
#   warnings 恰 1 条（n3 的 LEAF_INTENT 不在模板里）："1 个节点类型（LEAF_INTENT）不在当前
#     模板中，未参与消解；类型漂移常来自 LLM 抽取，建议先校对节点类型"
#     ⚠ 模板缺失/损坏时这条**不会出现**（异常被吞掉、仍 200，退化成只按名称合并）
#   错误分支抽查：缺 document → 400 ORG_GRAPH_DOCUMENT_REQUIRED「缺少 document 字段（图文档）」
#     （⚠ 与 /fill-gaps 的文案不同，那条不带括号后缀）；document.nodes 不是数组 → 同 400；
#     不存在的资产 → 404 ASSET_NOT_FOUND；?asset= 与 body.asset 同给时 **body 优先**

curl -s -o /dev/null -w '%{http_code}\n' -X POST "$BASE/fill-gaps" \
     -H 'Content-Type: application/json' --data-binary @/tmp/qt-doc.json
#   没配模型 ⇒ 期望 **503**（不是 501、也不是 200）；配了模型 ⇒ 200，
#   .data 的 keys 恰为 ["document","fills","rejected","warnings","stats"]
curl -s -X POST "$BASE/fill-gaps" -H 'Content-Type: application/json' \
     --data-binary @/tmp/qt-doc.json | jq '.error.code // (.data|{keys:keys_unsorted,stats})'
#   接了模型时看 stats.gaps：`collectFillGaps` **只看必填字段**（`if (!f.required) continue`），
#     所以上面这份文档在 intent-graph-v4 模板下恰有 **2** 个缺口——n1 与 n2 各缺 `node_role*`
#     （`title` 已有值；`description` 虽然写着占位词 "待补充"，但它**不是必填**，不产生缺口），
#     n3 的类型不在模板里 ⇒ `fields` 为空 ⇒ 一个缺口都不产生。gaps > 0 ⇒ **真的调一次模型**，
#     prompt 里含 "待填充缺口（2 个）" 抬头。fills[] 每项 7 键、rejected[] 每项 3 键，
#     reason 是五种逐字文案之一（见 02-api-contract.md §2.6）
#   ⚠ 缺口上限 **40**（`DEFAULT_GAP_CAP`，Node 是硬编码的 `collectFillGaps(doc, template, 40)`），
#     双层循环都带 `gaps.length < limit`，所以截断会**落在节点中途**（一个节点只出前几个缺口）
#   ⚠ 校验顺序是契约：document → asset → template → LLM。所以「缺 document」永远先于
#     「资产不存在」，「模板缺失（500 ORG_GRAPH_TEMPLATE_MISSING）」也先于「模型未配置」
#   ⚠ 无缺口时**压根不调模型**，但「模型未配置」的判定在缺口计算之前 ⇒
#     「无缺口 + 无模型」仍是 503，不会因为没活干就返回 200

# ⑩g 图谱审计：`POST /audit` 已下线（审核内核保留，唯一出口是 ⑩m 的 `/audit-stream`）。
#   原探针与错误分支（`ORG_GRAPH_AUDIT_DOC_REQUIRED`、asset→template→document 校验顺序、
#   分治 stats / batchDetail、#152 悬挂边缺陷）随端点一并删除；对应契约见 02-api-contract.md
#   §2.6「审核内核」。

# ⑩h 图谱知识测试集：`POST /eval-dataset` 已整体下线（评测数据集功能与 `EVAL_*` 错误码、
#   3 份 golden 一并移除），本节的 scaffold/derive/validate/save/load 探针全部删除。


# ⑩j 抽取进度查询（Phase 3 批次 3D-1a）：**只读**、零模型调用、不碰存储，可反复跑。
#   ⚠ 读的是**进程内存**里的进度表（Node 侧同款模块级 Map，重启即失、多副本不共享）⇒
#     这个端点**必须与 POST /extract 同切**，否则「POST 打到 Java、GET 打到 Node」
#     会让前端轮询**恒得 404**（与 /deploy-progress 必须跟 /deploy-graph 同切是同一类约束）
curl -s -o /dev/null -w '%{http_code}\n' "$BASE/extract-progress?jobId=smoke"           # 期望 **404**
curl -s "$BASE/extract-progress?jobId=smoke" | jq '{keys: keys_unsorted, code: .error.code}'
#   期望 {"keys":["success","error"],"code":"ORG_GRAPH_PROGRESS_NOT_FOUND"}——
#     **进程刚起来、进度表是空的，所以 404 是正确结果**（不是故障）。
#     3D-3 已交付 /extract ⇒ 「先 POST /extract 拿 jobId、再轮询本端点得 200」这条端到端
#     探针见下面的 ⑩k（⚠ 进度表在**进程内存**里，两条必须打到**同一个副本**）
#   ⚠ 缺参数与空参数也是 **404**，不是 400：Node 走 String(?jobId || '') ⇒ 折成 "" 再查不到
curl -s -o /dev/null -w '%{http_code}\n' "$BASE/extract-progress"                       # 期望 **404**
curl -s -o /dev/null -w '%{http_code}\n' "$BASE/extract-progress?jobId="                # 期望 **404**
curl -s -o /dev/null -w '%{http_code}\n' "$BASE/extract-progress?job=smoke"             # 期望 **404**
#   ⚠ 最后一条是**参数名写错**的情形：Node 读的是 **jobId**，`?job=` 会被静默忽略 ⇒ 同样 404。
#     Java 侧原来的 501 桩读的就是 `job`（笔误），批次 3D-1a 已按 Node 改正——
#     若宿主前端一直发的是 `job=`，那它在 Node 上**也一直是 404**，不是 Java 引入的回归
#   200 时 data 的键序固定为 jobId, completed, total, phase, gleanTotal，
#     且**值为 undefined 的键整个不出现**（不是 null）⇒ 前端解构必须给默认值；
#     phase 永不为空串（双重默认 'extracting'）；updatedAt 与 extra 的其它键**永不外泄**
#   过期口径是 Date.now() - updatedAt > 30 分钟（**严格** >），过期时**顺手删掉**条目再返回 null
#     ⇒ 同一个 jobId 第二次查也是 404，不是「查得到但标记为过期」

# ⑩k 分块抽取（Phase 3 批次 3D-3）：⚠ **零模型通道不落草稿但会写 staged 源模型**，
#   LLM 通道会写断点缓存（<asset>/drafts/extract-cache/）。请在一次性资产上跑。
#   ① 零模型通道（ID 直连）：**未配模型也应当 200**，这是与其它 AI 端点最大的不同
printf '功能ID,功能名称,父级ID\n1,客户管理,\n2,客户新增,1\n3,客户查询,1\n' > /tmp/smoke-id.csv
curl -s -X POST "$BASE/extract?asset=ccb-intent" -H 'Content-Type: application/json' \
     -d "{\"fileName\":\"smoke-id.csv\",\"content\":$(jq -Rs . /tmp/smoke-id.csv)}" \
  | jq '{keys: (.data | keys_unsorted), mode: .data.mode, nodes: (.data.document.nodes | length)}'
#   期望 keys = ["document","stats","mode","sourceModel","validation","entities","relations","resume"]
#        mode = "id-tree"、entities / relations 是**空数组**（真正的图在 document 里）
#   ⚠ 缺 content → **400** ORG_GRAPH_EXTRACT_CONTENT_REQUIRED「缺少 content 字段（文档内容）」；
#     资产写错 → **404** ORG_GRAPH_ASSET_NOT_FOUND（排在 content 校验**之后**）
#   ② 进度表端到端（同一副本！）：POST 带 jobId → GET 轮询得 200
curl -s -X POST "$BASE/extract?asset=ccb-intent" -H 'Content-Type: application/json' \
     -d "{\"jobId\":\"smoke-1\",\"fileName\":\"smoke-id.csv\",\"content\":$(jq -Rs . /tmp/smoke-id.csv)}" >/dev/null
curl -s "$BASE/extract-progress?jobId=smoke-1" | jq '{keys: (.data | keys_unsorted), code: .error.code}'
#   期望 {"keys":["jobId","completed","total","phase"],"code":null}——键序固定，
#     值为 undefined 的键**整个不出现**（这里没有 gleanTotal 是正常的）
#   ⚠ jobId 传 **0** 时路由**不写**进度表（JS 真值判定），随后 GET 恒 404，这是 Node 的既有口径
#   ③ LLM 通道：**没配模型 ⇒ 503**（不是 501、也不是 200）；配了模型 ⇒ 200 且 data 只有 4 个键
curl -s -o /dev/null -w '%{http_code}\n' -X POST "$BASE/extract?asset=ccb-intent" \
     -H 'Content-Type: application/json' \
     -d '{"fileName":"plain.txt","content":"客户管理包含客户新增与客户查询两个功能。"}'   # 期望 **503**
curl -s -X POST "$BASE/extract?asset=ccb-intent" -H 'Content-Type: application/json' \
     -d '{"fileName":"plain.txt","content":"客户管理包含客户新增与客户查询两个功能。"}' \
  | jq '.error.code'                                                    # "ORG_GRAPH_LLM_UNAVAILABLE"
#   配了模型后同一请求：jq '.data | keys_unsorted' 期望
#     ["entities","relations","stats","resume"]——**没有 document / mode / sourceModel / validation**
#   ④ 全失败：所有块都失败时是 **502** ORG_GRAPH_EXTRACT_ALL_FAILED
#     「分块抽取全部失败（N 块）：<首条 error 或 undefined>」，且此时**不清**断点缓存
#   ⚠ maxChunks 口径 min(max(Number(body.maxChunks) || 10, 10), 80)；gleaning 是**严格** !== false
#     （传 0 / "" / null / "false" 都算**开启**补捞）；isTabular 只看 fileName 后缀
#     \.(xlsx|xls|csv)\z ⇒ "a.csv\n" **不算**表格
#   ⚠ 请求体上限 **64MB**（/extract 在 LARGE_BODY_PATHS 里，见 ⑪）

# ⑩l 节点评审（Phase 3 批次 3E-1）：⚠ **专有外壳**——成功 `{items,generatedAt}`、
#   失败**裸** `{"error":"一句话"}`（**不套** `{success,data}`、**没有 `error.code`**）。
#   路径**不在 `$BASE` 前缀里**，另起一个变量。会出网调模型 ⇒ 请在一次性资产上跑；
#   不碰存储、不落草稿。
NREV=http://127.0.0.1:3000/api/graph-builder/tools/node-review
#   ① 四道门禁的**次序**（前三道都不出网，可反复跑）
curl -s -X POST "$NREV" -H 'Content-Type: application/json' -d '' | jq -c '.'
#     空体 → **400** {"error":"element.id 必填"}（⚠ 不是解析失败：`JSON.parse('') || {}` 的口径）
curl -s -X POST "$NREV" -H 'Content-Type: application/json' -d '   ' | jq -c '.'
#     **纯空白体 → 400** {"error":"请求体解析失败：…"}（⚠ 与空体**不同分支**，别在网关侧抹平）
curl -s -X POST "$NREV" -H 'Content-Type: application/json' -d '{oops' | jq -c '.'   # 同上 400
curl -s -X POST "$NREV" -H 'Content-Type: application/json' \
     -d '{"element":{"id":0,"kind":"node","data":{"name":"甲"}}}' | jq -c '.'          # 400 必填
#     ⚠ `element.id` 传 **0** 是假值 ⇒ 400；传 `"  "`（纯空白字符串）**却是真值 ⇒ 200**
#   ② `jq '.error.code'` 恒为 **null**（裸壳没有 code）⇒ 只能按 HTTP 状态码 + `.error` 字符串分支
curl -s -o /dev/null -w '%{http_code}\n' -X POST "$NREV" \
     -H 'Content-Type: application/json' -d '{}'                                        # 期望 400
#   ③ Content-Type **逐字带空格**（#207）：期望 `application/json; charset=utf-8`
curl -s -D- -o /dev/null -X POST "$NREV" -H 'Content-Type: application/json' -d '{}' \
  | grep -i '^content-type:'
#   ④ 资产解析：`assetId` 写错 → **404** {"error":"图谱资产不存在：nope"}
curl -s -X POST "$NREV" -H 'Content-Type: application/json' \
     -d '{"element":{"id":"n1","kind":"node","data":{"name":"余额查询"}},"assetId":"nope"}' | jq -c '.'
#   ⑤ 正常审核（配了模型 ⇒ **200** `{items,generatedAt}`；**没配模型 ⇒ 502**，⚠ **不是 503**）
curl -s -o /dev/null -w '%{http_code}\n' -X POST "$NREV" -H 'Content-Type: application/json' \
     -d '{"element":{"id":"n1","kind":"node","data":{"nodeType":"INTENT","name":"余额查询","description":"查询余额"}}}'
#     没配模型时期望 502 + {"error":"AI 审核服务调用失败：未配置 LLM API Key"}；
#     调用中失败 → 502 {"error":"AI 审核服务调用失败：<原因>"}（无 message 时回落 `未知错误`）；
#     模型回了非法 JSON → **502** {"error":"AI 审核结果解析失败"}
#   ⚠ **`data` 里一个可用字段都没有时，一次模型都不调、直接 200 空 items**
#     （`{"items":[],"generatedAt":"…"}`）——这是「没配模型也能 200」的唯一路径，
#     别把它当成模型通了；判据是 `generatedAt` 之外**没有**任何 502。
#   ⚠ `kind` 是 **`===` 严格比较**：传 `"EDGE"`（大写）**不走**边通道、退回节点文案；
#     `maxTokens` 固定 **12000**（不可由请求体覆盖）

# ⑩m SSE 流式审核（Phase 3 批次 3E-2）：⚠ **第五种响应形状**——`text/event-stream` 帧流，
#   每帧 `data: <json>` + 空行收尾；**HTTP 状态码恒 200**（头在校验之前就发出去了），
#   失败只能靠事件表达：既不套 `{success,data}`、也不是 ⑩l 那种裸 `{"error":"…"}`。
#   **不落盘**（findings 只推给调用方），可反复跑；接了模型才出网。台账 #297 起路径是
#   `/api/org-graph/audit-stream`，与其余 org-graph 端点同前缀；网关只需 `proxy_buffering off`
S="$BASE/audit-stream"
#   ① 三个响应头 + 状态码（台账 #297 起路径不再带 sessionId）
curl -s -D- -o /dev/null -X POST "$S" -H 'Content-Type: application/json' \
     -d '{"document":{"nodes":[],"edges":[]}}' \
  | grep -iE '^(HTTP/|content-type|cache-control|connection)'
#     期望 `content-type: text/event-stream; charset=utf-8`（⚠ **带空格**，与 ⑩l 的
#     `application/json; charset=utf-8` 同族但值不同）、`cache-control: no-cache`、
#     `connection: keep-alive`、状态 **200**
#   ② 帧的形状与终点：`-N` 关掉 curl 自己的缓冲才看得到逐帧吐出，`cat -A` 才看得到帧尾空行
curl -N -s -X POST "$S" -H 'Content-Type: application/json' \
     -d '{"document":{"nodes":[{"id":"n1","nodeType":"INTENT","name":"余额查询"}],"edges":[]}}' | cat -A
#     每帧 `data: {...}$` 后跟一个 `$`（空行）。**没配模型**时期望 **4 帧**：
#     `progress`(0/1，`规则检查完成，启动语义审查…`，⚠ 中文省略号) → `warning`
#     (`LLM 不可用：未配置 LLM API Key`) → `merged` → `done`。**配了模型**时是
#     `progress` → `findings`(batch 1) → `merged` → `done`（模型输出解析不出来才在 `merged`
#     **之后**补一帧 `warning`）⇒ ⚠ **两条 warning 的位置是相反的**，别在网关侧归一
#     **最后一帧恒为** `{"type":"done","summary":{nodes,edges,deterministic,semantic,batches,coverage}}`
#     （六键**顺序即契约**；`coverage` 是 `full`（小图）或 `batched`（大图分治））。
#     ⚠ **前端只能靠 `done` 判正常结束**：出错也是 200，状态码上看不出任何差别
#   ③ 负例：缺 `document` / `nodes` 不是数组 ⇒ 200 + **恰好一帧** error，之后立刻关流
curl -N -s -X POST "$S" -H 'Content-Type: application/json' -d '{}' | cat -A
#     期望 `data: {"type":"error","message":"缺少图谱文档"}$`（文案沿用已下线的
#     `POST /audit` 的 400 文案，但现在只有 SSE error 事件、没有错误码）
#   ④ 负例：资产不存在 ⇒ **200 + 零帧空 body**（⚠ **不是 404**：`resolveAsset` 抛在头发出之后，
#     Node 由外层 `.catch` 兜底 `res.end()`，Java 的 `AuditStreamService.stream` 自己 catch 住
#     并只记日志 ⇒ 两侧都是「静默空流」，宿主排查只能看服务端日志）
curl -s -o /dev/null -w '%{http_code} %{size_download}\n' -X POST "$S" \
     -H 'Content-Type: application/json' -d '{"asset":"nope","document":{"nodes":[],"edges":[]}}'
#     期望 `200 0`
#   ⑤ 请求体上限 **64MB**、且**超限不返 413**：这条路径整条不受 `BodyLimitFilter` 管辖（见 ⑪），
#     上限与折算由 `AuditStreamController.readBody` 自己复刻 Node 的 `parseBody(...).catch(()=>({}))`
#     ——超限 / IOException / 0 字节 / 解析失败**一律折成空对象**，于是全都表现为 ③ 那一帧 error
curl -s -o /dev/null -w '%{http_code}\n' -X POST "$S" -H 'Content-Type: application/json' \
     --data-binary @big-70mb.json                                               # 期望 200（不是 413）
#   ⚠ **网关三条硬约束**：① `proxy_buffering off`（否则帧被攒到最后一次性吐出，流式毫无意义）；
#     ② `client_max_body_size ≥ 64m`（网关自己先 413 就轮不到 Java 折空对象了）；
#     ③ 台账 #297 起 `builder-agent/**` 前缀已整体移除：网关**不要**再为它写任何
#     `location`；残留调用会落到 Java 的 /** 兜底并得到 404 ORG_GRAPH_ROUTE_NOT_FOUND

# ⑪ 请求体限制（验证 BodyLimitFilter 生效且不影响平台其它接口）
curl -s -o /dev/null -w '%{http_code}\n' -X POST "$BASE/save" \
     -H 'Content-Type: application/json' --data-binary @big-2mb.json                    # 期望 413
```

⑥ 的 `semanticDigest` 是最有价值的一条：它是「排序口径 + 键序 + 数字格式 + 摘要算法」
四件事的联合校验，对得上说明序列化层整体没有漂移（见 `03-parity-testing.md` §3.3）。

### 8.1 计算子进程（批次 V6）：真 fork 冒烟

`/api/vector-qa/**` 一个端点都没有（V7a/V7b 才有）⇒ **V6 的冒烟不走 HTTP**，
直接验「fork 一个 JVM 跑一次完整计算」这条链。①–④ 四种形态**都已在开发机实测通过**，
第 ⑤ 项（`mvn spring-boot:run`）**要在宿主机跑**（本机沙箱禁止监听套接字）。

```bash
cd graph-builder-java
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
mvn -B -o -DskipTests package
JAR=graph-builder-server/target/graph-builder-server-1.0.0.jar
MAIN=com.graphbuilder.core.vectorqa.VectorQaWorkerMain
PL=org.springframework.boot.loader.launch.PropertiesLauncher

# ① 无参 ⇒ 用法守卫：stdout 一行 JSON、stderr 是栈、退出码 1
env -i PATH=/usr/bin:/bin JAVA_HOME=$JAVA_HOME LANG=C.UTF-8 \
  $JAVA_HOME/bin/java -Xshare:auto -XX:TieredStopAtLevel=1 -cp $JAR \
  -Dloader.main=$MAIN $PL ; echo "exit=$?"
#   期望 stdout: {"type":"error","message":"用法：node tools/vector-qa/worker.js <任务目录> <运行ID>"}
#   ⚠ 文案里的 `node tools/vector-qa/worker.js` 是**照抄 Node 的**、不是笔误——它是给人看的复现命令

TASK=<数据根>/vector-qa/tasks/vq-<任务ID>          # 一个已向量化完成的任务目录
RUN=$(ls $TASK/runs | sed 's/^run-//;s/\.json$//' | head -1)

# ② 完整跑（**清空环境**，顺带验「模型 Key 漏不进去」）⇒ 退出码 0
env -i PATH=/usr/bin:/bin JAVA_HOME=$JAVA_HOME LANG=C.UTF-8 \
  $JAVA_HOME/bin/java -Xshare:auto -XX:TieredStopAtLevel=1 -cp $JAR \
  -Dloader.main=$MAIN $PL $TASK $RUN ; echo "exit=$?"
#   期望 stdout 依次: {"type":"progress","done":1,"total":N} … {"type":"progress","done":N,"total":N}
#                     {"type":"done"}
#   期望盘上: runs/run-$RUN/ 下 **11 张** .jsonl + 任务级 similarity-matrix.csv，
#             runs/run-$RUN.json 的 status=done、error=null、**没有 pid 键**（键被 delete 掉而不是置 null）

# ③ exploded classes（IDE 形态，朴素 -cp，不走 PropertiesLauncher）
CP=graph-builder-core/target/classes:<jackson-databind / -core / -annotations 三个 jar>
$JAVA_HOME/bin/java -cp "$CP" $MAIN $TASK $RUN ; echo "exit=$?"
#   期望 {"type":"done"}、exit=0、stderr **0 字节**

# ④ SIGTERM（= Process.destroy()）⇒ 退出码 143，盘上停在 running
$JAVA_HOME/bin/java -cp "$CP" $MAIN $TASK $RUN & sleep 3; kill -TERM $!; wait $!; echo "exit=$?"
#   期望 143（128+15），stderr 0 字节
#   ⚠ 运行记录会停在 status:"running" 且 pid 键还在——**这是刻意的**：worker 不装 shutdown hook
#     补终态，补终态是**父进程** finalizeRun 的事（V7b 接线后才有）

# ⑤ mvn spring-boot:run 形态（**要在宿主机跑**）
mvn -B spring-boot:run -pl graph-builder-server
#   ⚠ V6 阶段只需确认「上下文能起 + `vectorQaWorkerLauncher` Bean 在」（看启动日志或用
#     actuator/beans）；真正触发一次作业要等 **V7b** 把 19 个端点接上
```

⚠ 开发机上 ②③④ 用的语料有两份：一份是从 golden 的 `workerCheckBaseline.args` 铺出来的
**C1 语料**（18 items），一份是 **600 ID × 2 文本 = 1200 items / dim 1024** 的大语料
（一次完整跑 **10.8 s**，用来观察 SIGTERM 落在中途）。铺语料的口径：
`task.json` / `texts.json` / `vectors.index.json` 用紧凑 JSON，`vectors.f32` 用**小端 float32**
（Python 侧 `struct.pack('<%df' % dim, *values)`）。
⚠ **重跑同一个 `runId` 前要把运行记录重置回 `queued`**（否则 `status` 已经是 `done`，
键序与 `pid` 的位置都会与首跑不同，看起来像漂移）。

### 8.2 vector-qa（批次 V7，V8c 修注册路径、V8d 修 `OPTIONS` 派发面、V8e 修 `Content-Type` 的 wire 面）：HTTP 冒烟

`/api/vector-qa/**` 的 **19 个端点在 V7 全部实现**（路由表 `server/web/VectorQaRouter`、
业务半 `server/service/VectorQaService`、Servlet 皮 `VectorQaController`）。
下面这条链**要在宿主机跑**（本机沙箱禁止监听套接字）：按「环境 → 负例 → 上传 → 配置 →
向量化 → 质检 → 导出」的真实顺序走一遍，任一步的状态码或响应头不对就停下来查，别继续放流量。
①②**不需要任何数据**，可以先单独跑；③–⑨ 需要一份真的 `.xlsx`。

```bash
BASE=http://127.0.0.1:3000/api/vector-qa
VQ=<数据根>/vector-qa/tasks        # 或 graph-builder.vector-qa.data-dir 指过去的目录（§7）

# ① 环境面（不需要任务，最先跑；⚠ 它同时是「Spring 注册路径对不对」的自证）
curl -s "$BASE/env"
#   期望 200 + {"success":true,"data":{"enabled":…,"provider":…,"model":…,"dim":…}}
#   ⚠ 若拿到 404 ORG_GRAPH_ROUTE_NOT_FOUND + 服务端日志 No mapping for GET /api/vector-qa/env
#     ⇒ **不是数据问题，是注册路径拼错了**（类级与方法级 @RequestMapping 是拼接不是覆盖，
#     V8c 已修成 {"", "/**"}；回归钉 VectorQaControllerMappingTest，台账 #276）
#     ⇒ 此时**别继续往下跑、也别切 nginx**：19 个端点会全部 404
#   ⚠ enabled:false 时 ③ 的向量化与测试集上传都会 400 VECTOR_QA_EMBEDDING_DISABLED
#     ——先按 graph-builder 自己的方式配好 embedding Key（§7 的 llm.provider-keys.*）

# ② 路由与外壳（四条负例，一条都不能少）
curl -sD- -o /dev/null -X OPTIONS "$BASE/tasks" | head -8   # 期望 204 + 三条 CORS 头
#   ⚠ 逐字期望（批次 V8d）：HTTP/1.1 204 + Access-Control-Allow-Origin: *
#     + Access-Control-Allow-Methods: GET, POST, PUT, DELETE, OPTIONS
#     + Access-Control-Allow-Headers: Content-Type，**空体、无 Content-Type**，
#     **且没有 Allow / Accept-Patch**（多一条头就是分叉）。
#   ⚠ 若拿到 **200 + Allow: GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS** ⇒ vectorQaOptionsFilter
#     这个 Bean 被覆盖了或没装上（Spring 的 HttpOptionsHandler 截胡，dispatch 一次都没跑）；
#     回归钉 VectorQaOptionsFilterTest，台账 #279、03-parity-testing.md §3.42。
#   ⚠ 带 Origin 的浏览器真预检现在也是 204 + 那三条（#277 已关闭）：
#     curl -sD- -o /dev/null -X OPTIONS "$BASE/tasks" -H 'Origin: http://localhost:5173' \
#       -H 'Access-Control-Request-Method: POST' | head -8
curl -s "$BASE/nope"                                         # 期望 404 VECTOR_QA_NOT_FOUND「接口不存在」
curl -s -X POST "$BASE/tasks" -H 'Content-Type: application/json' -d '{'   # 期望 400 REQUEST_JSON_INVALID
head -c 20971521 /dev/zero | tr '\0' 'a' > /tmp/big.json                  # 20MB + 1 字节
curl -s -X POST "$BASE/tasks" -H 'Content-Type: application/json' --data-binary @/tmp/big.json
#   期望 413 REQUEST_TOO_LARGE「请求体超过 20 MB」（⚠ 网关的 client_max_body_size 必须 >20M，
#   否则拿到的是网关自己的 413 壳，见 §5.4）
#   ⚠ Content-Type 逐字是 application/json;charset=utf-8（分号后**没有**空格）；
#     而 ⑦⑧ 两条 CSV 下载是 text/csv; charset=utf-8（**有**空格）——两者刻意不同，别统一改

# ③ 上传（只接受 .xlsx；宿主排除 POI 时这里是**条件性 501**，见 §6.3）
TASK=$(curl -s -X POST "$BASE/tasks" -H 'Content-Type: application/json' \
  -d "{\"fileName\":\"smoke.xlsx\",\"base64\":\"$(base64 -w0 smoke.xlsx)\"}" \
  | python3 -c 'import sys,json;print(json.load(sys.stdin)["data"]["taskId"])')
echo "taskId=$TASK"; ls "$VQ/$TASK"                # 期望 source.xlsx 已落盘

# ④ 字段配置（先 dryRun 看校验，再真写）
curl -s -X PUT "$BASE/tasks/$TASK/config" -H 'Content-Type: application/json' \
  -d '{"config":{…},"dryRun":true}' | head -c 400
#   期望 {"dryRun":true,"config":…,"validation":…,"preview":…,"intent":…}（**五个键、这个序**）
curl -s -X PUT "$BASE/tasks/$TASK/config" -H 'Content-Type: application/json' -d '{"config":{…}}' >/dev/null
#   ⚠ preview.uniqueTexts 为 0 ⇒ 400 VECTOR_QA_CONFIG_INVALID「所选字段中没有可向量化的文本」
#   ⚠ 非 dryRun 且校验不过时，错误体的 details 里带 validation 与 preview 两面

# ⑤ 向量化（异步；position 0 = 正在执行，n = 队列第 n 位）
curl -s -X POST "$BASE/tasks/$TASK/embed"          # 期望 {"task":{…,"status":"embedding"},"position":0}
curl -s "$BASE/tasks/$TASK" | python3 -m json.tool | head -40
#   期望 task.json 全部键 + **末尾追加 activity**（三面：embedding / testsets / runs）
#   ⚠ 这一步会 fork 一个 JVM 跑 VectorQaWorkerMain（§8.1）；容器不给 fork 就换
#     InProcessVectorQaWorker（§4）。等到 status 变 ready 再往下；
#     中途重启服务会让它变 interrupted（可从断点重试）

# ⑥ 起一次质检 + 看运行详情
RUN=$(curl -s -X POST "$BASE/tasks/$TASK/runs" -H 'Content-Type: application/json' -d '{}' \
  | python3 -c 'import sys,json;print(json.load(sys.stdin)["data"]["runId"])')
curl -s "$BASE/tasks/$TASK/runs/$RUN"
#   期望 RunDetail = 运行文件全部键 + **末尾 progress、position 两键**（这个序是契约）

# ⑦ 明细分页与 CSV 导出（**列序就是契约**，前端按列序渲染）
curl -s "$BASE/tasks/$TASK/runs/$RUN/items?check=byId&page=1&pageSize=20" | head -c 300
#   期望 {"check","page","pageSize","total","columns":[{"key","label"}],"rows"}
curl -sD- -o /tmp/detail.csv "$BASE/tasks/$TASK/runs/$RUN/export?check=byId" | head -8
#   期望 Content-Disposition: attachment; filename="…"; filename*=UTF-8''…（**RFC 5987 那段不能丢**）
head -c 3 /tmp/detail.csv | xxd | head -1          # 期望 ef bb bf（BOM **只一次**）；行尾恒 CRLF

# ⑧ 相似度矩阵下载（流式，带 Content-Length）
curl -sD- -o /tmp/matrix.csv "$BASE/tasks/$TASK/matrix" | head -8
#   ⚠ 没跑过带矩阵的质检时这里是 null 面（三值条件 existsSync(matrix) || excluded.size）

# ⑨ 任务列表 / 克隆 / 删除（列表调用即触发一次惰性过期清理）
curl -s "$BASE/tasks" | head -c 300                # 期望 TaskListItem[]，createdAt 倒序
curl -s -X POST "$BASE/tasks/$TASK/clone" | head -c 200
curl -s -X DELETE "$BASE/tasks/$TASK"              # 期望 {"taskId":…,"deleted":true}
```

⚠ **四条网关硬约束**（`02-api-contract.md` §7.6 的 nginx 块里已有那条 `location`）：
① `/api/vector-qa/` **整条前缀一次切**、**不可与 Node 双跑**——两侧的 `prune` 会互删对方的任务目录；
② `client_max_body_size` **> 20m**，让 413 由 Java 来报（§5.4）；
③ **不要在这里注入 CORS 头**——`OPTIONS` 的那三条由 Java 侧原样保留（`05-vector-qa-migration-plan.md` §0 C5）；
④ **前端跨域时预检会 403**（台账 **#277**）——那三条头**只答给不带 `Origin` 的 `OPTIONS`**，
浏览器的**真预检**被 Spring 的 CORS 层抢答成 **403 `Invalid CORS request`**；
**同源部署不受影响**（上面②那发 `curl -X OPTIONS` 也照过），跨域则要把前端并到同一域、
或按 #277 新增一个只拦 `/api/vector-qa/*` 的 `Filter`（**别用 `add_header` 绕**：只会多出重复头、浏览器仍拒）。
⚠ **这条清单刻意不含 5 个端点**：测试集上传（`POST /tasks/:id/testsets`）、库外评测
（`POST …/testsets/:tsId/evaluate`）、等价 ID 清单（`PUT /tasks/:id/equivalence`）、
等价建议（`GET …/equivalence/suggest`）、取消（`POST /tasks/:id/cancel`）——
它们要一份**真的测试集**与**等价清单**，且取消要在作业真跑起来的时间窗里才看得见位置号
⇒ 属**前端真机联调**那一步（`05-vector-qa-migration-plan.md` §13 记为遗留）。
这 5 个端点的形状已由 golden 的 **L 段 182 例**逐字节钉住（写半 **89** 例），
冒烟只是「宿主环境里能不能真跑通」，不是「契约对不对」。
⚠ **`mvn spring-boot:run` 形态**（§8.1 的第 ⑤ 项）现在**可以真触发一次作业了**：
V6 那句「只需确认上下文能起 + Bean 在」已过时，按上面 ①–⑨ 走即可。

### 8.3 父进程关停面（批次 V8b）：真机验证

⚠ 这一面**沙箱里验不了**（禁绑端口，也不允许真退一个 JVM）⇒ 完整步骤与期望输出写在
**`../V9-host-runbook.md` §5**（起服务 → `kill -TERM` 优雅关停 → hook 落点 →
`kill -9` 走子进程轮询父 PID）。本节只留三条**判定要点**，宿主机上照着核：

```bash
# ① 优雅关停：起服务、发一个长作业（库内质检或向量化），再 SIGTERM 父进程
kill -TERM <java-pid>
#   期望日志出现「[vector-qa] 关停：已取消在跑/排队作业 N 个」，且**只出现一次**
#     （grep -c 应为 **1**；⚠ **没有作业时一行都不打**）
#   ⚠ 批次 V8e 之前这一行**在真机上根本不会出现**（行为却全对）：VectorQaLogSink.SYSTEM 走 System.Logger，
#     而 LogManager$Cleaner 会在关停时刻把 JUL 的 handler 全 reset 掉 ⇒ 桥被拆、日志静默丢失。
#     现在改成 SLF4J 了；若宿主把 VectorQaLogSink 换回 System.Logger 的实现，这一行会再次消失（§5.6）
#   ⚠ 批次 V8f 之前这一行会打**两行**（同一毫秒、线程名分别是 [tor-qa-shutdown] 与 [ionShutdownHook]）：
#     hook 与 destroyMethod 两条关停路径并发、cancelTaskWork 又不清 runActive ⇒ 两路各数一次（§5.6）。
#     行为无害（取消幂等），但 SIGTERM 与 5 s 等待各来一遍 ⇒ 关停墙钟可能翻倍
#   ⚠ 批次 V8g 之前，若关停时队列里还**排着**一条：取消活跃那条会触发 pumpRuns() 把排队那条
#     **白起一个子进程**，盘上却停在 "queued"（不是 "cancelled"），要等下次 StartupReconciler
#     收敛成 "interrupted"；沙箱侧表现为整例空转满 10 s 后失败（间歇 ≈1/11，§5.6）
#   ⚠ 批次 V8h 之前这一行会**彻底消失**（grep -c = 0、整个关停阶段无任何输出，而行为面全对）：
#     logging.register-shutdown-hook 缺省 true ⇒ LoggerContext.stop() 排在 SpringApplicationShutdownHook
#     的第 ③ 步，而 destroyMethod 跑在第 ① 步（closeAndWait 同步关上下文）里面 ⇒ hook 那一路先抢到作业、
#     stop() 数到 0 毫秒级返回 ⇒ 上下文立刻关完、logback 在 t+ε 被停 ⇒ 那行落进死 appender（§5.6）。
#     现在由「关停轮次闩」挡住：后到那一路必须 join 先到那一路的**完整一轮（含日志语句本身）**才返回
#     ⇒ 必然落盘、且只有一行
#   ⚠ 因此 stop() 现在会**阻塞**到本轮关停做完 ⇒ 墙钟可能比 V8g 那版**多几秒**（串行化了「取消」与
#     「关上下文」，但**不会翻倍**：沙箱探针实测 5.0217 s → 5.0244 / 5.0239 / 5.0232 s）；
#     判据仍是「在 TimeoutStopSec 内退出」，建议 **60**
#   期望 <data>/vector-qa/tasks/<taskId>/runs/<runId>.json 的 status 是 "cancelled"、**不是** "running"
#   期望 pgrep -f VectorQaWorkerMain 为空（计算子进程一个不剩）

# ② 无视 SIGTERM 的子进程：等满 kill-wait-millis（缺省 5000）后升级 SIGKILL
#   期望父进程退出耗时 ≈ 10 s（SIGTERM 等 5 s + SIGKILL 后再等 5 s；⚠ 队列是全局串行的 ⇒ 至多一个子进程，不是 5 s × N）
#   ⇒ systemd 的 TimeoutStopSec 必须大于它（建议 60，留出关上下文与 Tomcat 排空的余量）
#   要缩短就调 VECTOR_QA_KILL_WAIT_MILLIS（graph-builder.vector-qa.worker.kill-wait-millis）

# ③ kill -9 打给父进程：hook **不会跑**，靠子进程自己轮询父 PID（1 s）退出
kill -9 <java-pid>
#   期望子进程 1 s 内退出、退出码 **2**（EXIT_DISCONNECTED）；盘上停在 "running"，
#   由下次 GET /tasks 的 reconcile 收敛成 "interrupted"（Node 同语义，**不是回归**）
```

⚠ 关停面**没有 golden**（Node 的 fork 子进程靠 `process.on('disconnect')` 自己退 ⇒ 父进程侧
**没有对位物**）⇒ 沙箱里的验收是 `VectorQaMaintenanceTest` 的 **13 例**（V8b 的 **9** 例 + V8f 补的两颗
**并发交错**钉 + V8g 补的一颗**取消原子性**钉 + V8h 补的一颗**关停顺序**钉）+ 反向验证 **17 处**
（`03-parity-testing.md` §3.40）、**6 处**（**§3.45**，V8f）、**4 处**（**§3.46**，V8g）
与 **5 处**（**§3.47**，V8h）；
宿主机这一步验的是「**真的能收干净子进程**」，与单测互补、不可替代。
✅ **宿主机已实测通过（2026-11-13，批次 V8e 之前）**：§5.1 优雅关停（SIGTERM → 12 s 内父子全退、
盘上 `cancelled` + `已取消` + 无 `pid` 键、子进程消失）与 §5.3 硬杀（`kill -9` → worker ≤3 s 自退、
盘上刻意停留 `running` + `pid`、重启后 `StartupReconciler` 收敛成 `interrupted`
「质检过程中服务重启了，请重新发起」）**都逐字对上**；唯一偏差就是上面 ① 那行日志缺失
⇒ 由 **V8e** 修掉（`VectorQaLogSinkTest` 的 **4 例** + 反向验证 **3 处**，§3.44）。
✅ **V8e 已由用户在宿主机复验通过（2026-11-13，重打包后）**：① 那行关停日志**已落盘**、
CSV 与 matrix 的 wire 头都是 `text/csv; charset=utf-8`（**分号后有空格**）、`package` 成功
（**183 类 / 2005 例**、jar **45 MB**）。⚠ **同一轮撞出第五条**：那行日志打了**两行**
（同一毫秒、两个线程名）⇒ 由 **V8f** 修掉（`VectorQaMaintenanceTest` **9 → 11 例**
+ 反向验证 **6 处 → 5 RED + 1 ⓒ**，§3.45、台账 **#284**），**判据随之从「出现一行」
强化成「只出现一次（`grep -c` = 1）」**，**待重打包复验**。
✅ **V8f 与 V8g 都不需要新增宿主机步骤**：V8g 修的「取消对 `pumpRuns()` 的原子性」在沙箱内
已**确定性**钉住（`RecordingLauncher.signalDelayMillis` = 400 ms 把窗口放大成必然命中 ⇒
修前确定性 RED、修后确定性 GREEN）。重打包后照本节 ① 复验即可（那行 `grep -c` 应为 **1**）；
⚠ 若要**专门**验 V8g，就起**两条**运行（一条活跃、一条排队）再 SIGTERM ⇒ 盘上**两条都 `cancelled`**、
且 `pgrep -af VectorQaWorkerMain` 全程**只应看到一个**子进程（不许冒出第二个）。
✅ **V8h 也不需要新增宿主机步骤（沙箱内已用真 JVM + 真 `SIGTERM` 探针确定性钉住，2026-11-14）**：
修前 `grep -c` = **0**（而探针 trace 里 `logSink.info` **确实被调用**、`cancelled == 1`）、
修后**连跑三次都是 1**，那行是
`INFO … [tor-qa-shutdown] com.graphbuilder.server.vectorqa : [vector-qa] 关停：已取消在跑/排队作业 1 个`，
时间戳与 trace 的 `logSink.info RETURNED` **逐毫秒对上**；墙钟 `5.0217 s` → `5.0244 / 5.0239 / 5.0232 s`
（**没翻倍**）。⇒ 重打包后照本节 ① 复验即可，判据仍是那行 `grep -c` = **1**
（⚠ V8f 之前是 **2**、V8f–V8g 是 **0**）。⚠ 唯一要留意的是 `TimeoutStopSec`：`stop()` 现在会**阻塞**到
本轮关停（含 join，上界 ≈ **11 s**）做完 ⇒ 建议 **60**（见 §5.6 第五条陷阱）。
⚠ **V8h 的四条遗留**（详见 `05-vector-qa-migration-plan.md` §7.2 与 `03-parity-testing.md` §3.47）：
① join 上界 ≈ **11 s**，某轮**真超界**时 `stop()` 先行返回、那行**仍可能丢**
（刻意取舍：宁可丢一行日志，也不让挂死的关停路径把 JVM 钉住）；
② 宿主**覆盖** `vectorQaMaintenance` Bean ⇒ join 语义随之消失，顺序得由平台自己保证；
③ `ROUND_JOIN_MILLIS` 这个**上界本身没有钉**（钉它要跑 >11 s 的用例、并在套件里留一条永久阻塞线程）；
④ **run 侧认领的观测点被 join 消除**（反向验证 `G03` / `M02r` 由 RED 转 GREEN），
只在 join 超界、或子进程连 SIGKILL 都不理时才可见 ⇒ **刻意不加钉**（钉它要花一轮 10 s、
与 11 s 上界只差 1 s ⇒ 会引入间歇性，V8g 立的硬纪律不允许）。

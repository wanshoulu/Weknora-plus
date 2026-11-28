# 05 — vector-qa 模块移植方案（Phase 4）

> **状态：方案已定稿；V0 + V1a + V1b + V2a + V2b + V3a + V3b-1 + V3b-2 + V3b-3 + V3b-4 + V3b-5 + V4 + V5 + V6 + **V7（= V7a + V7b 合并成一轮）** + **V8** + **V8b** + **V8c** + **V8d** + **V8e** + **V8f** + **V8g** + **V8h** 已交付，只剩 V9 的「nginx 灰度切换 + 前端真机联调」两步（都需要宿主机，沙箱里做不了 ⇒ 记为遗留）。**
> 已落地的是 **core 侧 31 个类 / 11405 行**（`core/vectorqa/` **28** 类 **11022** + `core/text/JsUtf8` 123
> + `core/json/JsNumberNode` 142 + `core/json/JsObjectKeys` 118）+ **server 侧 22 个类 / 5693 行**
> （V2b 的 **6** 个 **716** 行：`WorkbookReader` SPI 42 + `PoiWorkbookReader` 92 + `SheetJsCell` 219
> + `SheetJsRange` 150 + `SheetJsGrid` 172 + `WorkbookReaderConfiguration` 41；
> V6 的 **3** 个 **705** 行：`VectorQaWorkerLauncher` SPI **148** + `ForkedJvmVectorQaWorker` **418**
> + `InProcessVectorQaWorker` **139**（V7 扩到 131、**V8** 修 `alive()` 竞态后 139、
> `ForkedJvmVectorQaWorker` 又被 **V8b** +2 行注释 ⇒ 418），⚠ 三个都被 V7 各扩了一点；
> **V7 的 11 个 3754 行**（⚠ **V8b** 给 `VectorQaJobRegistry` +67 ⇒ **1202**、
> `VectorQaMaintenance` +92 ⇒ **178**；**V8c** 给 `VectorQaController` +15 ⇒ **119**，V7 交付当时是 3580；
> ⚠ **V8d** 再给 `VectorQaController` +5 ⇒ **124**（抽出 `urlOf`，controller 与 filter 共用同一份 URL 拼法），
> 并**新增第 12 个类** `server/web/VectorQaOptionsFilter`（**108 行**）⇒ 那一组在 V8d 之后是 **12 个 / 3867 行**；
> ⚠ **V8e** 再给 `VectorQaController` +15 ⇒ **139**（`write` 里的 `Content-Type` 改走 `ContentTypeWriter`）、
> 给 `VectorQaLogSink` +24 ⇒ **84**（生产出口从 `System.Logger` 换成 SLF4J），
> 并**新增第 13 个类** `server/web/ContentTypeWriter`（**155 行**）⇒ 那一组在 V8e 之后是 **13 个 / 4061 行**；
> ⚠ **V8f** 再给 `VectorQaJobRegistry` +63 ⇒ **1265**（`cancelAllInFlight()` 的**逐 job 认领** + `releaseClaims`）、
> 给 `VectorQaMaintenance` +10 ⇒ **188**（两处「天然幂等」的假 javadoc 据实纠正）；
> ⚠ **V8g** 再给 `VectorQaJobRegistry` +15 ⇒ **1280**（把「认领」与「逐个取消」并进**同一次**持锁，
> 修掉「取消活跃那条 ⇒ waiter 清 `runActive` ⇒ `pumpRuns()` 把排队那条**白起一个子进程**」的竞态）
> ⇒ 那一组在 V8g 之后是 **13 个 / 4149 行**；
> ⚠ **V8h** 再给 `VectorQaMaintenance` +108 ⇒ **296**（「**关停轮次闩**」：后到那一路必须 join 先到那一路的
> **完整一轮（含日志语句本身）**才返回）、给 `VectorQaLogSink` +15 ⇒ **99**
> （据实补上「SLF4J 也**不**保证接收方还活着」那条边界），
> **类数不变**（零新类 / 零新 `@Bean`）⇒ 这一组现在是 **13 个 / 4272 行**）。
> ⚠ 这一行原写「**19** 个类（V2b 的 **5** 个…）」是**错的**：
> V2b 落地的是 **6** 个 ⇒ V8 据实修正；⚠ 上面**每一个合计数都是 V8h 之后的实测值**，
> `716 + 705 + 4272 = 5693`、`11405 + 5693 = 17098` 都真加过一遍）
> （⚠ **V3b-5 零新类**：只把 `VectorQaCsvExport` 从 45 行扩到 **668** 行；
> ⚠ **V4 新增 1 个主类** `VectorQaEvaluate`（**1013 行**）⇒ **`evaluate.js` 整文件清零**；
> ⚠ **V5 新增 4 个主类** `VectorQaEmbed`（**517 行**）/ `VectorQaException`（**135 行**）/
> `VectorQaEmbeddingPort`（**62 行**）/ `VectorQaEmbeddingAdapter`（**52 行**）⇒ **`embed.js` 整文件清零**；
> ⚠ **V6 新增 core 2 个主类** `VectorQaWorker`（**321 行**）/ `VectorQaWorkerMain`（**273 行**，⚠ **V8b** 改一行注释 ⇒ **274**）
> **+ server 3 个** `VectorQaWorkerLauncher`（**95 行**）/ `ForkedJvmVectorQaWorker`（**371 行**）/
> `InProcessVectorQaWorker`（**109 行**）⇒ **`worker.js` 整文件清零**，
> `tools/vector-qa/` **七个 Node 文件到此全部移植完毕**）；
> 对拍语料 **923 例（core，二十二段）+ 40 例（server workbook）+ 182 例（server routes，V7 新增）**
> = **1145 例**、机械抽取串 **157 → 250 条**（V7 新增 `routeSources` 的 **93** 条）、反向验证累计
> **928 → 1020 → 1037 → 1041 → 1049 → 1061 → 1067 → 1071 → 1078 处**（V8 的 92 处见 §7.2 与 `03-parity-testing.md` §3.39；
> **V8b 的 17 处**（父进程关停面）见 §7.2 末段与 `03-parity-testing.md` **§3.40**；
> **V8c 的 4 处**（Spring 注册路径面）见 §7.2 末段与 `03-parity-testing.md` **§3.41**；
> **V8d 的 8 处**（Servlet 派发面 = `OPTIONS` 到底谁答）见 §7.2 末段与 `03-parity-testing.md` **§3.42**；
> **V8e 的 12 处**（wire 面 **9** + 关停日志面 **3**）见 §7.2 末段与 `03-parity-testing.md` **§3.43 / §3.44**；
> **V8f 的 6 处**（关停双路径的**并发面** = hook 与 `destroyMethod` 谁答、答几次）
> 见 §7.2 末段与 `03-parity-testing.md` **§3.45**；
> **V8g 的 4 处**（取消对 `pumpRuns()` 的**原子性** = 认领与取消必须在同一次持锁里）
> 见 §7.2 末段与 `03-parity-testing.md` **§3.46**；
> **V8h 的 5 处**（关停日志与 logging 系统 teardown 的**发生顺序** = 后到那一路必须 join 先到那一路的完整一轮）
> 见 §7.2 末段与 `03-parity-testing.md` **§3.47**；⚠ 本轮另**重跑前批 7 处**，
> 其中 `G03`（run 侧认领）与 `M02`（不等认领一律等活跃运行）**由 RED 转 GREEN**
> ⇒ 登记「变异面已消除」**5 → 7 处**：join 把两轮**串行化**了，那两个变异体就没有可观测差别了）。
> ⚠ **V8b（父进程关停面）已交付**：`VectorQaMaintenance` 装/摘 shutdown hook（86 → **178** 行）
> + `VectorQaJobRegistry.cancelAllInFlight()`（1135 → **1202** 行）⇒ §5 D1 的「父死子亡」
> **双保险到此两重都落地**（V6 只交付了 worker 侧那一重），主代码 **+168 行对应 0 行 Node**
> （Node 的 fork 子进程靠 `process.on('disconnect')` 自己退 ⇒ 父进程侧**没有对位物**），
> 测试 **+457 行 / +1 类 / +9 例**（`VectorQaMaintenanceTest`，**Java-only**、不进 golden
> ⇒ 三份 md5 逐字未变）。真机 `kill -TERM` / `kill -9` 验证见 `../V9-host-runbook.md` §5。
> ⚠ **V8c（Spring 注册路径面）已交付**：修掉一条**只在真机上暴露**的 bug——
> V7 把 `dispatch` 的方法级 `@RequestMapping` 写成绝对前缀，与类级
> `@RequestMapping(VectorQaRouter.PREFIX)` **拼接**成 `/api/vector-qa/api/vector-qa/**`
> ⇒ **19 个端点在宿主机上全部 404**（V9 冒烟第①步 `GET /api/vector-qa/env` 拿到
> `ORG_GRAPH_ROUTE_NOT_FOUND`，日志 `No mapping for GET /api/vector-qa/env`；打双前缀反而能命中）。
> 修法：方法级只写**相对**路径 `@RequestMapping({"", "/**"})`
> ⇒ `VectorQaController` **104 → 119 行**（+15 全是那条「拼接不是覆盖」的警示注释）。
> ⚠ **它逃过了 V7/V8/V8b 三轮全绿**：L 段 182 例与 `VectorQaControllerTest` 8 例驱动的都是
> **直接构造**的 `VectorQaHttpRequest`、**绕开了 Spring 的注册与派发** ⇒
> **新立纪律「注册面也是被测面」**（台账 **#276**）。回归钉是
> `VectorQaControllerMappingTest`（**6 例 / 341 行**，**Java-only**、不进 golden
> ⇒ 三份 md5 逐字未变）+ **4 处反向验证全 RED**（累计 **1037 → 1041**）。
> ⚠ 顺带实测出一条**已知分歧**（台账 **#277**、§12 的 **R10**）：带 `Origin` 的
> **浏览器真预检**在 Java 侧被 Spring 的 `PreFlightHandler` 抢答成 **403 `Invalid CORS request`**，
> Node 是 **204 + 三条 CORS 头** ⇒ **同源部署不受影响**，跨域前端要加 `Filter`（新批次）。
> （✅ **这条已由 V8d 关闭**：用户拍板同源部署，`Filter` 也照样加了，真预检现在也是 204 + 三条头。）
> 真机复验步骤见 `../V9-host-runbook.md` §6。
> ⚠ **V8d（Servlet 派发面 = `OPTIONS` 到底谁答、在哪一层答）已交付**：宿主机复验 V8c 时
> `GET /api/vector-qa/env` 已 **200**、`mvn` **180 类 / 1983 例**全绿，但冒烟第②步那一发
> `OPTIONS /api/vector-qa/tasks` 拿到 **200 + `Allow`**（不是契约的 **204 + 三条 CORS 头**）——
> spring-webmvc **6.1.14** 的 `RequestMethodsRequestCondition` 对「**空** methods 列表 + `OPTIONS`」
> 硬编码**判不匹配** ⇒ 交给 Spring 自己的 `HttpOptionsHandler`，`dispatch` **一次都不跑**。
> 修法：新增 `server/web/VectorQaOptionsFilter`（**108 行**，`extends OncePerRequestFilter`，
> 装配成第 **27** 个 `@Bean @ConditionalOnMissingBean`），在进 `DispatcherServlet` **之前**
> 把这一发交回 router：**不抄一份头**（全部来自 `router.handle` 的捕获结果）、**不读请求体**
> （`body` 恒 `null`，对位 Node 在 `parseBody` 之前就 `writeHead`）、**只拦这一条前缀**
> （org-graph 那 51 个端点没有 `OPTIONS` 短路）、router 说不管就交回 chain（= Node 的 `return false`）。
> ⇒ `VectorQaController` **119 → 124**（抽出 `urlOf` 给两面共用）、`@Bean` **26 → 27**、
> Bean 覆盖点 **24 → 25**（vector-qa **7 → 8**）、端点数仍 **19**。
> ⚠ 另一条「只改注解」的路也实测**不通**：方法级**写全** method 列表能进 `dispatch`，
> 但 `FrameworkServlet.doOptions` 会**补一条** `Allow`（「响应里没有 `Allow` 就再跑一遍
> `HttpServlet.doOptions`」）⇒ 违反「正好三条头」；`spring.mvc.dispatch-options-request`
> 缺省已是 `true`，**不是**它的锅。
> ✅ **台账 #277 / §12 的 R10 就此关闭**（Filter 跑在 Spring 的 CORS 层之前 ⇒ 真预检也是 204 + 三条头；
> 同源部署 ⇒ **不需要**配 allowed origins）。回归钉是 `VectorQaOptionsFilterTest`
> （**9 例 / 310 行**，**Java-only**、不进 golden ⇒ 三份 md5 逐字未变，连续第四个零语料改动批次）
> + **8 处反向验证全 RED**（累计 **1041 → 1049**），并**修掉 V8c 留下的一条假保险**
> （`isInstanceOf(HandlerMethod.class)` 对 `HttpOptionsHandler` 也成立 ⇒ 绿了三轮）。
> ⇒ **新立纪律「注册面对了 ≠ Servlet 派发面对了」**（台账 **#279**、`03-parity-testing.md` **§3.42**）。
> ⚠ 真机复验步骤见 `../V9-host-runbook.md` §6（第②步期望 **204 + 三条头、无 `Allow`**）。
> （✅ **V8d 已由宿主机复验通过**：无 `Origin` 与带 `Origin` 的真预检都是 **204 + 三条头**、逐字对上；
> 冒烟 ①–⑨ 与 §5.1 / §5.3 关停面也全过，只剩下面 V8e 那两条新撞出来的偏差。）
> ⚠ **V8e（wire 面 + 关停日志面）已交付**：宿主机复验 V8d 时撞出**第三、第四条真 bug**。
> **① wire 面**：CSV 下载的响应头实际是 `Content-Type: text/csv;charset=utf-8`（**分号后无空格**），
> 契约要 `text/csv; charset=utf-8`。⚠ **用户原本猜「源码用了 `setContentType`，改成
> `setHeader/addHeader` 就能绕过」——这个猜想是错的**：源码本来就在走 `setHeader`，
> 而 Tomcat 对这个头有**特例**（先解析成 `contentInfo`、提交时再重新序列化）⇒
> 探针实测 **四条标准 API 全部归一化**，输入侧各种变体也一个都救不回来
> ⇒ **纯 Servlet API 表达不出带空格的字面量**。修法：新增 `server/web/ContentTypeWriter`
> （**155 行**，**全程反射、不 import 任何 `org.apache.catalina.*`**）——标准 `setHeader` →
> 字面量与 `getContentType()` 逐字相同就**短路**（JSON 那条与全部 Mock 场景 ⇒ 零行为变化）→
> 否则剥 `ServletResponseWrapper` 链、反射 `ResponseFacade#response` 拿到
> `coyote.getMimeHeaders()`，**先 `setContentType(null)` 清掉两侧 `contentInfo`**
> （`Http11Processor.prepareResponse` 会用它**覆盖**头表，字节码偏移 **223–243**，所以这步不能省）、
> 再 `setValue("Content-Type").setString(字面量)`；反射任一步失败**静默降级**成
> 「保留容器归一化后的值」，绝不让响应少一个头。⚠ **顺带修掉同族第三处**：org-graph 的 SSE
> （`AuditStreamController` 的 `text/event-stream; charset=utf-8`）在真机上同样少一个空格，
> 而它既有的钉子只在 Mock 层 ⇒ 照不到。⚠ **同族第四处刻意没修**：`GraphBuilderToolsController`
> 的 `application/json; charset=utf-8` 走 `ResponseEntity`，要修得把正文改成自己写
> （序列化路径会从 `MappingJackson2HttpMessageConverter` 换成手写）⇒ 牵连面比这个空格大得多，
> 只把它那条**在真机上是假的** javadoc 断言据实纠正了。
> **② 关停日志面**：§5.1 优雅关停**行为全对**（12 s 内父子全退、盘上 `cancelled` + `已取消` +
> 无 `pid` 键、子进程消失），但 stdout 里**没有**那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」，
> 整个日志文件无任何 shutdown 痕迹。⚠ **用户原本猜「logback 没注册 shutdownHook ⇒ 没 flush」——
> 真因也不是这个**：`VectorQaLogSink.SYSTEM` 走 `System.Logger`，而 JDK 内建的 `LoggerFinder`
> （`sun.util.logging.internal.LoggingProviderImpl$JULWrapper`，`ServiceLoader` 实测为空）把它接到
> **JUL** 上、Boot 再用 `SLF4JBridgeHandler` 接到 logback；而 `java.util.logging.LogManager`
> **自己**注册了关停钩子（`LogManager$Cleaner`），JVM 关停时它先 `reset()` 掉**所有** JUL handler
> ⇒ **桥被拆**。探针实测（3/3 次复现，不是竞态）：运行期 JUL 根 handler =
> `1[org.slf4j.bridge.SLF4JBridgeHandler]`，**关停时刻 = `0[]`** ⇒ `System.Logger` 那两条**全丢**，
> 而**同一时刻直接走 SLF4J 的那条每次都落盘**；`logging.register-shutdown-hook` 两种取值下结论相同。
> 修法：`VectorQaLogSink.SYSTEM` 换成 **SLF4J**，**logger 名保持
> `com.graphbuilder.server.vectorqa` 这个字面量**（刻意不是类名）⇒ 运行期输出形状与
> `logging.level.com.graphbuilder` 的过滤逐字不变。⚠ **core 侧的 `System.Logger` 一律不动**
> （core 零第三方依赖这条线要守），其余四个 server 类不在关停路径上 ⇒ 也刻意不动。
> ⇒ 主代码 **+211 行**（vector-qa 计数内；`ContentTypeWriter` **155** 新写 +
> `VectorQaController` **+15** + `VectorQaLogSink` **+24**；⚠ 另有 org-graph 侧
> `AuditStreamController` **+8** 与 `GraphBuilderToolsController` **+9** 纯 javadoc **不计入**）、
> 测试 **+471 行 / +2 类 / +13 例**（`ContentTypeWriterTest` **9 例 / 317 行**：真 connector
> `Response` + `ResponseFacade` **不绑端口**，按 `prepareResponse` 的规则投影出「wire 值」再断言，
> 含**根因对照组**「只用 `setHeader` ⇒ 少空格」；`VectorQaLogSinkTest` **4 例 / 149 行**：
> logback `ListAppender` + 把 JUL 根 handler **全摘掉**复现关停时刻；
> 另给 `ServerConfigurationWiringTest` 补 1 条断言、例数仍 **8**）
> + **12 处反向验证全 RED**（累计 **1049 → 1061**）。⚠ **零语料改动**（连续第五个）
> ⇒ 三份 golden 的 md5 **逐字未变**：wire 头的形状与那行日志文案在 Node 侧的对位物**早在 golden 里**，
> 本轮改的是「**谁在哪一层把它写出去**」。⇒ **新立纪律两条**：① **wire 面 ≠ 容器 API 面**
> （容器会把 `Content-Type` **重新序列化**，而 `MockHttpServletResponse` **不归一化** ⇒
> 既有测试「看起来一直是对的」）；② **关停路径上别用 `System.Logger`**
> （台账 **#281 / #282**、`03-parity-testing.md` **§3.43 / §3.44**）。
> ⚠ 真机复验步骤见 `../V9-host-runbook.md` §6 第 ⑦⑧ 步（`Content-Type` **分号后必须有那一个空格**）
> 与 §5.1（SIGTERM 后 stdout 要出现那行关停日志）。
> ✅ **V8e 的三步已由用户在宿主机复验通过**（2026-11-13，重打包后）：`package` 成功
> （**183 类 / 2005 例**全绿、jar **45 MB**）、CSV 与 matrix 的 wire 头都是
> `text/csv; charset=utf-8`（**分号后有空格**，BOM 一次 / CRLF / RFC 5987 回归无损，JSON 壳与
> `OPTIONS` 的 204 + 三条头不受影响）、§5.1 那行关停日志**已落盘**（`VectorQaLogSink` 走 SLF4J 生效）。
>
> ⚠ **`V8f` 又修掉了同一轮撞出来的第五条真 bug：关停双路径的「并发面」**（台账 **#284**、
> `03-parity-testing.md` **§3.45**）。现象：SIGTERM 时那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」
> 打了**两行**——线程名分别是 `[tor-qa-shutdown]` 与 `[ionShutdownHook]`、**同一毫秒**，
> 而手册 §5.1 的判据是「**一行**」。⚠ **这次用户的猜测是对的**（确实是两条路径都触发了取消 + 日志），
> 但真因更深一层：**V8b 自己写进 javadoc 的那条不变式是假的**——「`cancelAllInFlight()` 天然幂等：
> 第一路收完之后队列已空、`runActive` 已清 ⇒ 第二路返回 0、连日志都不打」**只在顺序调用时成立**。
> 真机 SIGTERM 下 `VectorQaMaintenance` 的**两条**关停路径（`start()` 装的 JVM shutdown hook
> 与 Spring 的 `@Bean(destroyMethod = "stop")`）**同一毫秒并发**，而
> `VectorQaJobRegistry.cancelTaskWork(taskId, false)` 对**活跃**运行只置 `cancelled` 标志、
> **不清** `runActive`（清它是 waiter 线程在子进程退出**之后**的事）⇒ 两路都数到同一个作业、
> 各返回 1、各打一行、各发一发 `terminate()`、各等一轮 `KILL_WAIT_MILLIS`（5 s）
> ⇒ **关停墙钟可能翻倍**（取消本身幂等 ⇒ 盘上与子进程**行为无害**，所以「§5.1 ✅」都没拦住它）。
> 旧测试 `hookAndDestroyPathDoNotCancelTwice` 钉的正是**顺序**交错 ⇒ `1992 例全绿` 照不到，
> 与 V8c / V8d / V8e **同一族**逃逸：「测试钉住一个交错，真机跑另一个交错」。
> 修法：`cancelAllInFlight()` 在 `lock` 里**逐 job 认领**（`EmbedJob` / `RunJob` 各加
> `volatile boolean shutdownClaimed`）——**认领到的才取消、才等 `exited` 闩、才计数**，
> 没认领到的**立刻返回 0**（于是调用方 `cancelled > 0` 那个判定让日志只打一行）。
> ⚠ **刻意不做「只取消一次」的一次性闸门**（会留下 V8b 早就点出的洞：两路之间**新排进来**的作业
> 永远没人取消）——认领挂在 **job 对象**上 ⇒ 新作业标志天然 `false`、后到那一路照样认领；
> ⚠ 新增 `releaseClaims(...)` **只在半途抛 `RuntimeException` 时**回滚认领（保住双保险）；
> ⚠ `cancelInFlight()` **仍不走 `synchronized`**（抢 `this` 监视器会让后到那一路**阻塞着**等前一路
> 5 s + 5 s ⇒ 墙钟翻倍）；⚠ `cancelTaskWork` **一行未动**（golden 对拍面 `routes/vector-qa.js:552`）。
> ⇒ 主代码 **+73 行**（`VectorQaJobRegistry` **1202 → 1265**、`VectorQaMaintenance` **178 → 188**
> 两处假 javadoc 据实纠正）、**零新类 / 零新 `@Bean` / 零新依赖 / 零改 `pom.xml`**；
> 测试 **+98 行 / +2 例、零新增测试类**（`VectorQaMaintenanceTest` **9 → 11**：
> `hookAndDestroyPathRacingCancelOnlyOnce` 用 `CyclicBarrier` 让两路**同一毫秒**放闸 +
> `launcher.ignoreSigterm = true` 让 `runActive` **挂住** ⇒ **确定性**复现真机交错，断 `signals`
> `containsExactly("SIGTERM","SIGKILL")`、日志 `containsExactly` **一行**、盘上 `cancelled`、
> 活跃位已清；`racingPathsClaimAnInFlightEmbeddingJobOnlyOnce` 是向量化那一侧的同款 =
> **第二个观测点**，且不吃那 5 s）
> + **6 处反向验证 → 5 RED + 1 ⓒ**（累计 **1061 → 1067**；⚠ `M01` 去掉 embed 侧认领**第一版是 GREEN**
> ⇒ 补上那颗钉子才转红，`M04` 去掉 `releaseClaims` 回滚是**真无观测点**——沙箱是 **root**、
> 无法对 store 做故障注入）。⚠ **零语料改动**（**连续第六个**）⇒ 三份 golden 的 md5 **逐字未变**：
> Node 侧**根本没有「两条关停路径」**这回事，`cancelAllInFlight()` 本身就零 golden 覆盖。
> ⇒ **新立纪律一条**：**并发面也是被测面**——双路径 / 多线程的**互斥**不能用**顺序**调用钉
> （台账 **#284**、`03-parity-testing.md` **§3.45**）。
> ⚠ 真机复验步骤见 `../V9-host-runbook.md` **§5.1**：那行日志 `grep -c` 应为 **1**
> （V8f 之前是同一毫秒的 **2**），且**关停墙钟不再翻倍**（只等一轮 5 s + 5 s）。
>
> ⚠ **`V8g` 修掉的不是用户报的 bug，而是跑 V8f 收尾门禁时撞出来的一次「间歇性失败」**
> （台账 **#286**、`03-parity-testing.md` **§3.46**）。现象：`-Dtest=VectorQaMaintenanceTest`
> 的 11 例挂 1 例（`stopCancelsQueuedRunsAtOnceAndNeverLaunchesThem` 报
> `expected: "cancelled" but was: "queued"`、整例 **10.04 s**）。三条自证 ⇒ 判定为
> **一直存在的竞态**、**不许靠复跑洗绿**：① 单跑那 1 例 **0.379 s 全绿**；② 整类连跑
> **10 次全绿**（≈1/11 间歇）；③ 三份源码与 V8f 收尾**逐字节相同**（md5 / mtime 都对得上）。
> 根因比 V8f 又深一层：V8f 把「**认领**」放进 `lock`、「按 `taskId` **逐个取消**」留在**锁外** ⇒
> 取消**活跃**那条会让 waiter 走 `finishRun` 清掉 `runActive`，紧接着 **`pumpRuns()`**
> 把**排队**那条提起来**真启动一个子进程**；第二轮 `cancelTaskWork` 若恰好在 `job.child`
> 还没赋值那一刻看到它，就会**只置 `cancelled`、一发 `terminate()` 都发不出去**。
> 三个后果与实测逐字对上：① 关停期间**白起一个子进程**（真机上是孤儿，靠 worker 的
> 父 PID 看门狗 ≤3 s 自退）② 盘上停在 **`queued`**（要等下次 `StartupReconciler`
> 收敛成 `interrupted`）③ 测试侧 `awaitIdle` **空转满 10 s** 后失败。
> 修法：**认领 + 取消并进同一次 `synchronized (lock)`**（`lock` 可重入、段内无任何等闩动作）；
> ⚠ **`await(active.exited, KILL_WAIT_MILLIS)` 与升级 SIGKILL 刻意留在锁外**——挪进去就是**自锁**
> （反向验证 `G02` 实测 **5 红**、整类从 ≈11 s 变 **81.32 s**）；⚠ `cancelTaskWork` **一行未动**
> （golden 对拍面 `routes/vector-qa.js:552`）⇒ 主代码 **+15 行**（`VectorQaJobRegistry`
> **1265 → 1280**）、**零新类 / 零新 `@Bean` / 零新依赖 / 零改 `pom.xml`**；
> 测试 **+39 行 / +1 例、零新增测试类**（`VectorQaMaintenanceTest` **11 → 12**：
> `cancellingTheActiveRunMustNotPumpTheQueuedOne`，钉法是给 `RecordingLauncher` 加一个
> **`signalDelayMillis` 旋钮**——发完信号**卡在调用方线程里 400 ms**，把原本只有几微秒的窗口
> **放大成必然命中**；修前**确定性 RED**（`launches` 里真的多出排队那条 runId）、修后**确定性 GREEN**）
> + **4 处反向验证 → 3 RED + 1 ⓒ**（累计 **1067 → 1071**；`G03` = V8f 的 `M01b` **仍 1 红**
> ⇒ 这次重构**没弄松** V8f 那颗钉；`G04` 去掉 `releaseClaims` 回滚是**真无观测点**，与 `M04` 同一面）。
> ⚠ **零语料改动**（**连续第七个**）⇒ 三份 golden 的 md5 **逐字未变**：
> **Node 侧没有对位物**（单线程 ⇒ 那个取消循环**天生原子**，压根没有「waiter 清掉活跃位后
> 队列自己往前走」这回事）。⇒ **新立纪律一条**：**间歇性失败一律当缺陷查到底、不许靠复跑洗绿**；
> 钉法 = 给假协作者加**延时旋钮**把微秒级窗口放大成**必然命中**（台账 **#286**、**§3.46**）。
> ⚠ 真机复验**不需要新步骤**（这一面沙箱内已确定性钉住）；重打包后照 `../V9-host-runbook.md`
> **§5.1** 复验 V8f 那行日志即可（`grep -c` 应为 **1**）。要**专门**验 V8g 就起**两条**运行
> （一条活跃、一条排队）再 SIGTERM ⇒ 盘上**两条都 `cancelled`**、`pgrep -af VectorQaWorkerMain`
> 全程**只应看到一个**子进程。⚠ **遗留**：关停**期间新排进来**的作业仍可能被 `pumpRuns()` 启动
> （`cancelAllInFlight()` 返回**之后**入队的那一条）——与 V8f 记的「同一个 `taskId` 在两路之间
> 又排进一个新作业」同族窄口，属既有行为、未修。
>
> ⚠ **`V8h` 修掉的是用户在宿主机复验 V8f/V8g 时撞出来的第六条真机偏差**（台账 **#288**、`03-parity-testing.md` **§3.47**）。
> 现象：**行为面全部正确**（在作业真 `running` 时发 `SIGTERM`：父进程 **12 s** 内退出、盘上那条运行落
> `cancelled` + `已取消` + 无 `pid` 键、**零孤儿**子进程、重启后 `StartupReconciler` 收敛正常），
> 但手册 §5.1 那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个」从 stdout 里**彻底消失**（`grep -c` = **0**），
> 而且**整个关停阶段无任何日志输出**。用户给的两条猜测（「逐 job 认领改造后**日志路径没走到**」/
> 「logback 在 JVM 退出时**没 flush**」）⚠ **两条都被实证否证**。
> 根因（`javap -p -c` 反编译 `spring-boot-3.3.5.jar` 逐条核过 + 沙箱内**真 JVM + 真 `SIGTERM`** 探针）：
> `logging.register-shutdown-hook` 缺省 **true** ⇒ `LogbackLoggingSystem.getShutdownHandler()`（字节码就是
> **`LoggerContext.stop()`**）被挂进 Spring 自己的 `SpringApplicationShutdownHook`，而那个 hook 是
> **三步顺序**的：① `contexts.forEach(this::closeAndWait)`（**同步**关上下文，`destroyMethod` 就在这里面）
> → ② … → ③ **`handlerActions.forEach(Runnable::run)`** = 停日志系统。
> V8f 的逐 job 认领让 hook 那一路（**没有**关上下文的开销、天生有 head start）**几乎总是先抢到**作业
> ⇒ `stop()` 那一轮数到 `0`、**毫秒级返回** ⇒ `context.close()` 立刻走完 ⇒ 第 ③ 步把 **logback 停掉**
> ⇒ hook 那一路在 **t+5 s**（真机 t+10 s）才写的那行**落进死 appender**。
> 探针铁证（修前 `r1`）：stdout `grep -c` = **0**，而旁路 trace 里 `logSink.info CALLED` **明明发生了**
> 且 `cancelled == 1`（认领与计数全对），trace 里**完全没有** `[ionShutdownHook]` 的 `logSink` 调用。
> ⚠ **`V8e` 时为什么看得见**（那时是**两行**）：V8f 之前两路**各跑完整一轮**（各等 5 s + 5 s）
> ⇒ `stop()` 把 `context.close()` **阻塞了 ~10 s** ⇒ logback 一直活着。**`V8f` 修掉「两行」的同时，
> 无意中也拆掉了「挡住 logback teardown」这个副作用** ⇒ 变成 0 行。
> 修法：把那个**副作用升格成显式契约**——`VectorQaMaintenance` 里加一个「**关停轮次闩**」（`roundLock` + `roundLatch`）：
> **后到的那一路必须 join 先到那一路的完整一轮（含日志语句本身）才返回**。
> `enterRound()` **先换闩再 await**（反过来会留一个「第三路看到我还没挂牌」的窗口）、
> `exitRound()` 的 `countDown` **刻意放在日志之后**、join **有上界**
> `ROUND_JOIN_MILLIS = KILL_WAIT_MILLIS * 2 + 1000` ≈ **11 s**（= 一轮关停的最坏耗时；≪ Spring 自己的 **10 分钟**）、
> join 之后**仍然跑自己那一遍**（⇒ V8f 那个「一次性闸门会漏掉新排进来的作业」的洞**没被重新打开**，
> 变异 `H03` 就是把 join 换成闸门、**RED**）。
> ⚠ **无死锁**：`stop()` 是 `synchronized(this)`，但 hook 体走的 `cancelInFlight()` **刻意不 `synchronized`**
> ⇒ 后到那一路等的是 `roundLatch`（**不**需要 `this` 监视器）；`roundLock` 段内**绝不 await**。
> ⚠ **墙钟仍是一轮**（join 的是**同一轮**、不是再来一轮）⇒ V8f 压回来的「不翻倍」没丢：
> 探针实测修前 `r1` **5.0217 s** / 修后 `r2`–`r4` **5.0244 / 5.0239 / 5.0232 s**，且修后
> `grep -c '关停：已取消'` = **1 / 1 / 1**（stdout 那行的时间戳与 trace 里 `logSink.info RETURNED` **逐毫秒对上**）。
> ⚠ `VectorQaJobRegistry` **一行未改**（md5 仍 `e5edf72c…`、`grep -c shutdownClaimed` 仍 **8**）⇒ V8g 划好的锁边界与
> `G01`/`G02` 全保持；`cancelTaskWork` 仍一行未动（golden 对拍面）⇒ 主代码 **+123 行**
> （`VectorQaMaintenance` **188 → 296**、`VectorQaLogSink` **84 → 99**）、**零新类 / 零新 `@Bean` / 零新依赖 / 零改 `pom.xml`**；
> 测试 **+62 行 / +1 例、零新增测试类**（`VectorQaMaintenanceTest` **12 → 13**：
> `theLatePathMustNotReturnBeforeTheShutdownLogLineIsWritten`，钉法是给 `CollectingLogs` 加两个旋钮——
> `enteredShutdownLine`（让主线程**确定性地**知道「另一路已经进到那行日志里」）与 `logDelayMillis`
> （把「进了 `info()` 但还没写完」放大成必然命中）；⚠ 断言的是**顺序**性质：
> **`stop()` 返回的那一刻**那行已在盘上——只断「最终有那一行」的话，**没有 join 也一样绿** ⇒ 照不到本 bug；
> 修前**确定性 RED**（`stop()` **0.023 s** 就返回了，日志还差 400 ms））
> + **新增 5 处反向验证 → 3 RED + 1 ⓒ + 1 ⓓ**（累计 **1071 → 1078**；`H01` 不 join / `H02` `countDown` 挪到日志之前 /
> `H03` 换成一次性闸门——**三颗全 RED**；`H04` 去掉 join 上界 = **ⓒ**（在全部「一轮 ≤ 11 s」的可达输入上恒等，
> 能区分两者的那种输入下原码是**刻意**放弃等待的）；`H05` 先 await 再换闩 = **ⓓ**（生产上关停路径**只有两条**，
> 第三路不存在 ⇒ 那条分支不可达））。
> ⚠ **重跑前批 7 处**：`H06`（= V8f 的 `M01`，embed 侧认领）/ `G01` / `M03r` / `M05r` / `G02r` **仍 RED**
> （其中 `M03r` **5 红**、`M05r` **6 红**都比上一批**多一颗** = 新钉；`G02r` 整类 **91.73 s** = 自锁那颗）；
> ⚠⚠ 但 **`G03`（run 侧认领互斥）与 `M02`（不等认领、一律等活跃运行）由 RED 转 GREEN**
> ⇒ 按「跑绿先怀疑夹具」查到底：**join 把两轮完全串行化了**——后到那一路的 `cancelAllInFlight()`
> 是在先到那一路**连日志都打完之后**才开始的，而先到那一路**不等到活跃子进程退出就不返回**，
> 子进程一退 waiter 就清掉 `runActive` ⇒ 第二轮进来时 `cancelTaskWork` 那一段**根本命中不了**，
> 子进程也**早已退出** ⇒ `await(exited)` 立刻返回、既不多等也不多杀 ⇒ 两个变异体**没有可观测差别**。
> ⚠ 结论**不是**「run 侧认领变成死代码了」，而是「**它的观测点被 join 吃掉了**」：认领仍**承重**，
> 但只在两种病态输入下才可见——① join **超界**（一轮 > 11 s）⇒ 两轮重新重叠；
> ② 子进程**连 `SIGKILL` 都不理**（例如卡在 D 状态）⇒ 第一轮返回时作业**仍在册**。
> 钉这两种输入都要花一轮 **2 × `KILL_WAIT` = 10 s** 且与 **11 s** 上界只差 **1 s** ⇒ 会引入**间歇性**
> （V8g 立的硬纪律**不允许**）⇒ **刻意不加**，改为登记「**变异面已消除**」（**5 → 7 处**）并写进遗留；
> ⚠ 同时 **embed 侧的认领仍确定性 RED**（`H06`：embed 作业阻塞在端口调用里、两轮之间**必然仍在册**）
> ⇒ 「逐 job 认领」这个机制**整体仍在被看守**，只是 run 那一侧的观测点消失了。
> ⚠ **零语料改动**（**连续第八个**）⇒ 三份 golden 的 md5 **逐字未变**：**Node 侧没有对位物**
> （单线程 + `console.log` **天生直达 stdout**，既没有「两条关停路径」，也没有「logging 系统会被框架停掉」这回事）。
> ⇒ **新立纪律两条**：① **「日志能不能落盘」是发生顺序问题、不是门面选择问题**——
> V8e 把出口从 `System.Logger` 换到 SLF4J 只保证了「**有人接**」，**不**保证「**接的时候还活着**」；
> 凡是**在关停路径上与框架并发写日志**的代码，都必须有一个**顺序闩**把自己挡在 logging teardown 之前。
> ② **给一个重复副作用去重时，要先查它是不是顺带承担着另一个隐性职责**——V8f 把「两行」修成「一行」时，
> 顺手拆掉了「`stop()` 阻塞 `context.close()` ⇒ logback 还活着」这个**没人写下来的契约**，
> 于是修好一个偏差、开出另一个（而 `0 行` 比 `2 行` **更难发现**：行为面全对）。
> ⚠ **别去改 `logging.register-shutdown-hook` 来「修」这一条**：那只是掩盖症状（且宿主自己的配置未必跟着改）。
> ⚠ 真机复验**不需要新步骤**（这一面沙箱内已用真 JVM + 真 `SIGTERM` 确定性钉住）：重打包后照
> `../V9-host-runbook.md` **§5.1** 复验即可——那行 `grep -c` 应为 **1**（V8f 之前是 **2**、V8f–V8g 是 **0**），
> 行为面判据**不变**；⚠ 墙钟可能比 V8g 那版**多几秒**（join 把「取消」与「关上下文」串行化了），
> 判据仍是「在 `TimeoutStopSec` 内退出」（手册建议 **60**）。
> ⚠ **遗留**：join 的上界是 **11 s**；若某轮真超界（例如待取消的任务多到写盘就花掉 11 s），
> `stop()` 会先行返回、logback 可能又抢在前面 ⇒ 那行**仍可能丢**（属刻意取舍：宁可丢一行日志，
> 也不让一条挂死的关停路径把 JVM 钉住）；⚠ 宿主若**覆盖** `vectorQaMaintenance` Bean（把清理交给平台定时任务），
> join 语义随之消失 ⇒ 平台必须自己保证「关停日志在 logging 系统 teardown 之前写完」。
> ⚠ **红线第 8 条与 §12 的 R3 已在 V3b-4 关闭**（`EXACT_PAIR_LIMIT` 的近似降级分支本体真跑过）
> ⇒ 20 条红线里**再没有开着的 R 项**，§6 的第 **10 / 11** 条（CSV 导出）**已由 V3b-5 落地**，
> 第 **12** 条的**生成条件三值逻辑**（`worker.js:59` 那一行）**已由 V6 落地**
> ⇒ ⚠ **§6 的 20 条红线到此全部关闭**；
> ⚠ **V4 不新增也不关闭任何红线**（`evaluate.js` 复用 V3b-5 已钉住的 `BY_ID_COLUMNS` 与 `toCsv`）。
> ⚠ **V5 同样不新增也不关闭任何红线**：§6 那 20 条里没有一条讲 `embed.js`
> （分段 / `segmentHash` / 断点续跑 / 维度守卫 / 缓存抽检五条口径全靠 **E 段 79 例**语料自证）。
> ⚠ **V6 关闭第 12 条、且不新增红线**——它是**唯一**被 V6 关掉的红线，
> M5 那 **3 例**专钉 `fs.existsSync(matrixFile) || excluded.size ? null : matrixFile` 的三值。
> ⚠ **端点数 0 → 19（V7 已翻）**：`/api/vector-qa/**` 的 **19 个端点全部实现**，
> `@Bean` **20 → 26**、Bean 覆盖点 **18 → 24**（六个新覆盖点：`vectorQaStore` /
> `vectorQaEmbeddingPort` / `vectorQaJobRegistry` / `vectorQaService` / `vectorQaRouter` /
> `vectorQaMaintenance`；⚠ **V8d 再加一个** `vectorQaOptionsFilter` ⇒ 现值 `@Bean` **27**、
> 覆盖点 **25**、vector-qa 覆盖点 **8**）。⚠ **切换仍是「整条前缀一次切」**（§10.2 的结论一行没变：
> 两侧的 `prune` 会互删任务目录 ⇒ 不可与 Node 双跑），线上什么时候翻由宿主网关决定。
> 本文是 `00-migration-plan.md` §「明确不移植」里 `routes/vector-qa.js` + `tools/vector-qa/*`
> 那一条的**翻案**：向量质检域也要移植到 Java（JDK 17，落进本工程两个模块）。
>
> **第一约束是契约冻结**：前端（`web/src/pages/VectorQa/*` 5 个文件 +
> `web/src/api/vectorQa.ts` 743 行，合计 **2279 行**）**不在范围内、一行不改**。
> 所以 19 个端点的响应形状、字段名、错误码、下载响应头、分页与过滤参数
> 必须与 Node **逐字节一致**——`vectorQa.ts` 里那 **39 个 TypeScript interface**
> 就是现成的、机器可读的契约清单（V0 已逐条核对，结果见 §3.4）。

---

## 0. 决策记录（已拍板，2026-11-11）

| # | 议题 | 决策 | 影响 |
| --- | --- | --- | --- |
| **D1** | 计算子进程模型 | **fork JVM**（`ProcessBuilder` 拉起 `VectorQaWorkerMain`），保留进程隔离、「不调模型」的结构性保证、SIGTERM→5s→SIGKILL | `InProcessVectorQaWorker` 降级为**测试夹具专用**（对拍时注入），不作为生产可选项交付；`vector-qa.worker.mode` 配置项**取消**（少一个可配错的开关） |
| **OQ-1** | fat jar 场景的 classpath | **`PropertiesLauncher`**：`java -cp <自身 jar> -Dloader.main=com.graphbuilder.core.vectorqa.VectorQaWorkerMain org.springframework.boot.loader.launch.PropertiesLauncher <taskDir> <runId>` | ⚠ **连带后果**：worker 依赖 fat jar 存在 ⇒ §12 的 **R2 一度从「风险」升级为「硬前置」**——`04-integration-guide.md` §3 记的那 **7 个 `spring-boot-maven-plugin` 构件必须先进本地仓库**，否则连普通 jar 都出不来（`-DskipBootJar` 那条离线出口对本模块**不适用**）。✅ **该前置已于 2026-11-11 实测解除**：七个构件全在本地仓库（`plexus-utils:1.1` 只需 POM），`mvn -B -o -DskipTests package` **离线** BUILD SUCCESS ⇒ fat jar **44 MB** / `BOOT-INF/lib` **49** 个嵌套 jar；⚠ 且 **`PropertiesLauncher.class` 随默认的 `JarLauncher` 布局一起打进了 jar** ⇒ 上面这条命令**照抄可用、不需要改 pom**（不必切 `<layout>ZIP</layout>`），已实测能解析到 `BOOT-INF/classes` 与 `BOOT-INF/lib`。启动器要**自动探测**：`java.class.path` 是单个 jar ⇒ 走 PropertiesLauncher；是目录/多条目（IDE、`mvn spring-boot:run`、exploded）⇒ 走朴素 `-cp`。✅ **「父死子亡」也已拍板（2026-11-11）**：worker 侧**父 PID 轮询（1 s）+ 父进程 `addShutdownHook`** 双保险，细节见 §5 D1 ⇒ **本行两个半个问题全部关闭，Phase 4 无未决项** |
| **OQ-2** | 多副本 | **不需要**，明确按**单副本**部署 | 队列、`position`、`deleting`、子进程句柄全部留在进程内存（`VectorQaJobRegistry` 不是 Bean）；**不做**队列外置。宿主若哪天要横向扩容，等于重开一个方案 |
| **C1** | 上线方式 | **接受「`/api/vector-qa/` 整条前缀一次切」**，不与 Node 双跑 | §10.2 的 prune 双跑风险由**部署纪律**兜住，不需要额外代码；nginx 分组表加一行「vector-qa：整条切，禁止双跑」 |
| **C2** | POI（OQ-6） | **宿主引入 `poi-ooxml:5.3.0`**（默认实现 `PoiWorkbookReader` 生效） | 上传端点开箱可用，**不产生** vector-qa 侧的条件性 501；`NotPorted.capability` 那条退避路径只作防御性保留 |
| **C3** | worker 堆与规模（OQ-5） | 默认 **`-Xmx1g`**（写进 `vector-qa.worker.jvm-args` 默认值），规模上限**未实测** ⇒ 用两条兜底：① worker 的 OOM / 非零退出**显式翻译**成可读错误（不能只留「计算子进程异常退出」）；② `EXACT_PAIR_LIMIT=30M` 的近似分支靠**机械抽取阈值 + 变异体**验证（§12 R3），不靠真实语料 | 配置项 `vector-qa.worker.jvm-args` 默认值改为 `-Xmx1g -Xshare:auto -XX:TieredStopAtLevel=1` |
| ~~**C4**~~（✅ **已解除**） | 7 个 Maven 坐标 | ~~由宿主侧拉进本地仓库，**V6 之前到位**~~ ⇒ **2026-11-11 实测已全部在本地仓库**，`mvn -B -o -DskipTests package` **离线出 44 MB fat jar** | 见 §9 的开工前置注记（已翻 ✅） |
| **C5** | CORS（OQ-7） | **Java 保留 Node 那三条头**（`OPTIONS` → 204 + `Allow-Origin: *` / `Allow-Methods` / `Allow-Headers`），前端零改动 | ⚠ 变成一条**部署约束**：宿主网关**不得**在 `/api/vector-qa/` 上重复注入 CORS 头（重复的 `Access-Control-Allow-Origin` 会被浏览器拒绝）。写进 `04-integration-guide.md` §5.3 |
| **C6** | TTL（OQ-8） | 保留 Node 的 7 天语义，**并新增 `ttl-days=0` 表示永不清理** | 这是 Node 没有的能力 ⇒ 实现时登记为**新增偏离**（编号接 #219 之后），并在 `02-api-contract.md` 注明「Java 超集」 |
| **C7** | `data/` 介质（OQ-4） | **本地卷 / NFS**，且生产 `DATA_DIR` 就是 Node 现在那份卷 | 历史任务与 `embed-partial/` 断点可被直接接管；`VectorQaStore` 不必接对象存储（OQ-4 关闭） |
| **C8** | Node 的 54 个既有测试（OQ-3） | **只当行为清单逐条勾选**，断言以 golden 为准 | V8 的验收物里加一份「54 例 → golden 段/例名」的对照表，不复刻测试代码 |

---

## 1. 范围

### 1.1 在范围内

- `routes/vector-qa.js`（**998 行**）：19 个端点 + 作业队列 + 取消/删除 + 过期清理 + 重启恢复。
- `tools/vector-qa/*`（**2081 行**，7 个文件）：存储、工作簿解析、文本抽取配置、
  向量化、库内质检、库外评测、计算子进程入口。
- 它依赖的 `tools/embedding-service.js`：**已在批次 2C-2c 移植**
  （`core/embedding/EmbeddingService`），本方案只做**接口对齐**，不重写。
- 新增 `/api/vector-qa/**` 的 Java 落点、配置项、SPI、对拍语料与文档。

### 1.2 不在范围内

| 项 | 理由 |
| --- | --- |
| `web/src/pages/VectorQa/*` + `web/src/api/vectorQa.ts`（2279 行） | 前端不移植（与 `00-migration-plan.md` 既有口径一致）；改成**契约冻结的输入** |
| `tests/vector-qa-core.test.js`（777 行 / 40 例）+ `tests/vector-qa-routes.test.js`（588 行 / 14 例） | 不复刻代码，只当**行为清单**逐条勾选（Java 侧另建对拍语料，见 §7） |
| `services/builder-agent/`（Python） | 与 vector-qa 无耦合，**不移植**（台账 **#297** 起对话建图整体移除，Java 侧连代理都不再提供） |
| Node 侧 `xlsx`（SheetJS 0.18.5）依赖本身 | 不移植整个 SheetJS，只移植 vector-qa **实际用到的那三个调用**的口径（见 §5 D2） |

---

## 2. Node 侧现状盘点

| 文件 | 行 | 职责 | Java 落点（§4） |
| --- | --- | --- | --- |
| `routes/vector-qa.js` | 998 | 19 端点、双单并发队列、取消/删除、prune、重启恢复、CSV 下载 | `server/web/VectorQaController` + `server/service/VectorQaService` + `VectorQaJobRegistry` |
| `tools/vector-qa/checks.js` | 1061 | **数值核心**：数据集构建、余弦、分位数、直方图、排名与判定、十项明细、ID 对分级、文本体检、CSV 导出列 | **数值核 ✅ V3a 已交付**：`core/vectorqa/VectorQaMaths`（384 行，九个纯数值函数 + `EXACT_PAIR_LIMIT` / `HIST_BIN` / `HIST_BINS` / `FINE_BINS` / `FINE_SCALE` 五个常量）+ `VectorQaDataset`（188 行，`buildDataset`）；**前置纯函数 ✅ V3b-1 已交付**：`VectorQaEquivalence`（370 行）+ `VectorQaRunParams`（327 行）+ `VectorQaChecks`（363 行，⚠ V3b-1 只落了**排序判定那半边**）；**文本体检 ✅ V3b-2 已交付**：`VectorQaTextChecks`（420 行，`textChecks` + `PLACEHOLDER_RE` + 八个 record + 七个文案常量）+ 共享工具类 `core/json/JsObjectKeys`（118 行，⚠ **不属于 vector-qa**）；**易混淆 ID 对与判定汇总 ✅ V3b-3 已交付**：`VectorQaPairs`（**1399 行**，`buildPairs`（`:669–:806`）+ `summarizeJudged` / `byIdAccuracy` / `idTierOf` / `idTierLabel` / `idHealth` / `wrongByRank` 六个汇总函数（`:809–:897`）+ 九组常量 + 十四个 record；⚠ 另把 `VectorQaMaths.sortValues` 提成**公共 API**，`buildPairs` 的 `correctMargins` 与 V3b-4 的 `interVals` 共用）；**库内质检主体 ✅ V3b-4 已交付**：`VectorQaChecks` 补齐 `runChecks`（363 → **1390 行**，**288 行 Node** 的十项明细 + `summary` 八键 + `details` 十一张表 + **21 个 record** + `SEVERITIES` / `SEVERITY_LABELS` / `METHOD_EXACT` / `METHOD_HISTOGRAM` 四个常量面 + `jsCompare` / `isTruthy` / `orEmpty` / `countTrue` / `nullableNumber` 五个 JS 语义件）+ `VectorQaMatrixWriter`（**157 行**，`openMatrixWriter`）+ `VectorQaCsvExport`（**45 行**，⚠ 本批只装 `csvCell`）；**CSV 导出面 ✅ V3b-5 已交付**：`VectorQaCsvExport` 45 → **668 行**（`toCsv` / `pct` / `directionText` / `conflictText` / `evidenceText` 五个函数 + `DETAIL_COLUMNS` **十一张**列定义表 / **101 列** + `BY_ID_COLUMNS` **10 列** + `Column` record）⇒ **`checks.js` 到此整文件清零**（账面余额见 §8.1） |
| `tools/vector-qa/texts.js` | 315 | 默认配置、意图列识别、配置校验、单元格切分、文本抽取、预览、告警 | `core/vectorqa/VectorQaTexts` + `VectorQaConfig` |
| `tools/vector-qa/store.js` | 257 | 任务目录、ID 生成与校验、TTL、原子写、JSONL、`vectors.f32` 读写、克隆、过期清理 | `core/vectorqa/VectorQaStore` + `VectorQaIds` + `VectorQaVectors` + `VectorQaJsonl` |
| `tools/vector-qa/evaluate.js` | 172 | 测试集解析、库外评测、拒识扫描 | `core/vectorqa/VectorQaEvaluate` |
| `tools/vector-qa/embed.js` | 134 | 分段向量化（100/段）、断点续跑、维度一致性、缓存抽检 | **✅ V5 已交付（整文件清零）**：`core/vectorqa/VectorQaEmbed`（**517 行**，`embedAll` / `embedQueries` / `segmentHash` / `segFile` / `EMBED_SEGMENT_SIZE=100`）+ **三个原计划里没有的类**：`VectorQaException`（**135 行**，`code` / `statusCode` / `jsString()`）/ `VectorQaEmbeddingPort`（**62 行**，对 `EmbeddingService` 的**三方法**只读接口 ⇒ 语料可注入假服务）/ `VectorQaEmbeddingAdapter`（**52 行**，默认实现，⚠ **尚未装配**，V7b 才注册成 Bean） |
| `tools/vector-qa/worker.js` | 105 | **计算子进程入口**：只读任务目录、不调模型、IPC 报进度、父死子亡 | `core/vectorqa/VectorQaWorkerMain`（可执行 main）+ `server/spi/VectorQaWorkerLauncher` |
| `tools/vector-qa/workbook.js` | 37 | xlsx / csv → `{name, headers, rows}`（AOA，保留原始类型）+ `summarizeSheets` / `getSheet` 两个纯函数 | **CSV 通道 ✅ V2a 已交付**：`core/vectorqa/VectorQaCsv`（577 行）+ `VectorQaWorkbook`（138 行）+ `VectorQaTextFormatException` + `core/text/JsUtf8`；**xlsx 通道 ✅ V2b 已交付**：`server/spi/WorkbookReader`（42 行）+ `server/adapter/PoiWorkbookReader`（92 行）+ 从 `PoiXlsxTextExtractor` 提出的 `SheetJsCell`（219 行）/ `SheetJsRange`（150 行）/ `SheetJsGrid`（172 行）+ `server/config/WorkbookReaderConfiguration`（41 行）+ `core/vectorqa/VectorQaBinaryFormats`（200 行，`firstbyte` 的 buffer 支）+ `core/json/JsNumberNode`（142 行，JS 数字字面量） |
| **合计** | **3079** | — | 预计 Java 主代码 **≈ 7700 行**（§8.1） |

外部依赖只有五个：`xlsx`（SheetJS）、`../tools/embedding-service`（已移植）、
`child_process`（`spawn`）、`crypto`（`randomBytes` / `sha256`）、`fs`/`path`。
⇒ **Java 侧零新增第三方依赖**：POI 已在工程里（`<optional>`），
`crypto` 用 `SecureRandom` + `MessageDigest`，`spawn` 用 `ProcessBuilder`。

---

## 3. 契约冻结清单

### 3.1 19 个端点

前缀 `/api/vector-qa`，路由表在 `routes/vector-qa.js:932`（`ROUTES` 数组，`:param` 段匹配）。

| # | 方法 | 路径 | 请求体 / 查询参数 | `data` 形状（要点） |
| --- | --- | --- | --- | --- |
| 1 | GET | `/env` | — | `{enabled, provider, model, dim}`（`embeddingStatus()` 的投影） |
| 2 | GET | `/tasks` | — | 任务列表项数组（**调用即触发一次惰性 `prune()`**） |
| 3 | POST | `/tasks` | `{fileName, base64, name?}` | `{taskId, expiresAt, task}`；只接受 `.xlsx` |
| 4 | GET | `/tasks/:id` | — | `TaskDetail`（含等价组与意图的合成视图） |
| 5 | DELETE | `/tasks/:id` | — | `{taskId, deleted:true}` |
| 6 | PUT | `/tasks/:id/config` | `{config, dryRun?}` | `{task, validation, preview}` 或 `{dryRun:true, config, validation, preview}` |
| 7 | PUT | `/tasks/:id/intent` | `{..., dryRun?}` | `{task, validation, intent}` 或 dryRun 形状 |
| 8 | POST | `/tasks/:id/embed` | — | `{task, position}`（`position`：0=正在跑，n=队列第 n 位） |
| 9 | POST | `/tasks/:id/cancel` | — | `{embedding:boolean, testsets:number, runs:number}` |
| 10 | POST | `/tasks/:id/runs` | `RunParams` 的部分键 | `{runId, status, position}` |
| 11 | GET | `/tasks/:id/runs/:runId` | — | `RunDetail`（`headline` / `summary` / `params` / `equivalence` / …） |
| 12 | GET | `/tasks/:id/runs/:runId/items` | `check,page,pageSize,q,format=raw,<过滤键>` | `{check,page,pageSize,total,columns:[{key,label}],rows}` |
| 13 | GET | `/tasks/:id/runs/:runId/export` | 同上（无分页） | **CSV 下载**（裸响应，不套外壳） |
| 14 | GET | `/tasks/:id/matrix` | — | **CSV 下载**（流式，带 `Content-Length`） |
| 15 | POST | `/tasks/:id/testsets` | `{fileName, base64}` | `TestsetSummary & {position}`；接受 `.xlsx` / `.csv` |
| 16 | POST | `/tasks/:id/testsets/:tsId/evaluate` | `RunParams` 的部分键 | `{runId, status, position}` |
| 17 | PUT | `/tasks/:id/equivalence` | `{text, fileName?}` | `{equivalence, warnings?}` |
| 18 | GET | `/tasks/:id/equivalence/suggest` | `excludeNonIntent` | `EquivalenceSuggestion` |
| 19 | POST | `/tasks/:id/clone` | — | `{taskId, expiresAt, task}` |

### 3.2 外壳、头与错误

- 成功：`{success:true, data:<handler 返回值>}`；handler 返回 `RAW` 符号时**不套外壳**
  （两个下载端点自己写响应头与流）。
- 失败：`{success:false, error:{code, message[, details]}}`；
  **未识别的异常**一律 500 + `VECTOR_QA_INTERNAL_ERROR`，并在服务端打整栈日志。
- ⚠ `Content-Type: application/json;charset=utf-8`（**分号后没有空格**）+ `Cache-Control: no-store`。
  这与 `/api/org-graph/*` 的 `application/json; charset=utf-8`（**带空格**）、
  以及 `node-review` 的带空格版**都不同** ⇒ 别照抄既有断言，三个前缀三套头。
- ⚠ 请求体上限 **20MB**（`MAX_BODY_BYTES`），与 org-graph 的「默认 1MB / 白名单 64MB」是两套：
  超限 413 `REQUEST_TOO_LARGE`「请求体超过 20 MB」，坏 JSON 400 `REQUEST_JSON_INVALID`。
  两个错误码 Java 侧**已存在**（`core/error/ErrorCodes.java:71`、`:72`），复用即可。
- 未匹配路由 ⇒ 404 `VECTOR_QA_NOT_FOUND`「接口不存在」（**不是** `ORG_GRAPH_ROUTE_NOT_FOUND`）。
- `OPTIONS` ⇒ 204 + `Access-Control-Allow-Origin: *` /
  `Allow-Methods: GET, POST, PUT, DELETE, OPTIONS` / `Allow-Headers: Content-Type`。
- 下载头：`Content-Disposition: attachment; filename="<非 \x20-\x7e 折成 _>"; filename*=UTF-8''<encodeURIComponent>`；
  **前端只读 `filename*`**（`vectorQa.ts:611` 的正则），ASCII 兜底那半段是给浏览器的。
  CSV 正文 = `\uFEFF` BOM + `\r\n` 行分隔 + **末尾还有一个 `\r\n`**。
- 15 个 `VECTOR_QA_*` 错误码（括号为 Node 侧出现次数）：
  `STATUS_INVALID`(10)、`BAD_REQUEST`(8)、`PARSE_FAILED`(6)、`CANCELLED`(6)、
  `DIM_MISMATCH`(5)、`NOT_FOUND`(4)、`EMBEDDING_DISABLED`(4)、`TASK_BUSY`(3)、
  `EMBED_FAILED`(3)、`CONFIG_INVALID`(3)、`TASK_NOT_FOUND`(2)、`DATA_DIR`(2)、
  `CACHE_INCONSISTENT`(2)、`INTERRUPTED`(1)、`INTERNAL_ERROR`(1)。
  ⚠ `NOT_FOUND` 与 `TASK_NOT_FOUND` **是两个码**，用在不同位置，不能合并。

### 3.3 状态机与字面量（前端直接渲染中文）

- 任务 6 态：`uploaded / configured / embedding / ready / failed / interrupted`，
  中文标签「已上传 / 已配置 / 向量化中 / 向量已生成 / 向量化失败 / 已中断」。
- 运行 6 态：`queued / running / done / failed / cancelled / interrupted`。
- 判定 4 态：`correct / wrong / indistinguishable / not_evaluable`
  →「正确 / 误判 / 无法区分 / 无法评测」。
- ID 对 3 级：`must / suggest / optional` →「必须处理 / 建议处理 / 酌情处理」；
  离群 3 级：`strong / medium / mild` →「明显 / 较明显 / 轻微」。
- 聚合 3 种：`max / topkMean / vote`；ID 体检 5 档：`zero / low / partial / full / none`。
- ⚠ `RunParams` 里 `excludeNonIntent` / `pairWrongRatePct` / `pairLowMarginPct` /
  `idLowAccuracyPct` / `outlierStrongGap` / `outlierMediumGap` 六个键在**旧运行记录里是缺席的**
  （不是 `null`）⇒ Java 序列化时必须**保持缺席**，前端靠 `?:` 判可选。

### 3.4 前端 39 个 interface 的逐条核对结果（V0 已做）

`web/src/api/vectorQa.ts` 里是 **39 个** `export interface`（初稿写的 34 个是错的，已改）。
逐条与 Node handler 的返回对象核对后，**字段名与嵌套结构全部对得上**，
但核对出 **10 条「键存在性 / 形状」规则**——它们不体现在任何字段名上，
却是移植最容易写错的地方（写错的后果是前端拿到 `undefined` 而不是报错，极难发现）。
契约正文已落进 `02-api-contract.md` §7.4；这里保留 Node 侧的证据位置：

| # | 规则 | Node 位置 |
| --- | --- | --- |
| 1 | `GET /tasks/:id` = `{...task, activity}` ⇒ `activity` **恒存在**（TS 标 `?` 只是宽容）且**排在 task.json 全部键之后** | `routes/vector-qa.js:664` |
| 2 | `activity.embedding` / `testsets[]` 把 progress **摊平**（`{queued,position,cancelling,done,total,cacheHits,…}`），而 `runs[].progress` 是**嵌套**的 `{done,total}` 或 `null`；`testsets[]` 的 `tsId` 在最前 | `:158`–`:168` |
| 3 | `headline` **三种形状**：evaluate 型 6 键；check 型有 `looColumns` 时 `{loo:[…]}`；没有时**平铺** 4 键（**没有 `loo` 键**） | `:187`–`:212` |
| 4 | `zeroIds` / `pairsMust` 等 4 个 pairs 键 / `outliersStrong` 是**条件缺席**（`...(cond ? {k:v} : {})`），不是 `null` | `:187`–`:212` |
| 5 | `runSummaryOf` 的 `intent` = `publicIntent(run.intent)`：**剥掉 `excludedIds`**、其余键序保留，`null` 原样；`testsetId`/`startedAt`/`finishedAt`/`error` 走 `\|\| null` | `:213`、`:292` |
| 6 | `GET …/runs/:runId` = `{...run, progress, position}`：两键**追加末尾**、无作业时都是 **`null`**；`summary`/`detailCounts` 只有 `done` 才有 ⇒ 其余状态**缺席** | `:773` |
| 7 | `taskListItem` 是**投影**：`preview` 只留 3 键、`embedding` 只留 3 键且门禁是「存在**且**有 `model`」、`runs`/`testsets` 是**数字**不是数组 | `:632` |
| 8 | 测试集**两种形状**：磁盘 `testsets/<id>.json` 含 `rows`/`vectors`，`task.json` 摘要不含；`errorCode` **只在失败时追加** | `:848` |
| 9 | `PUT …/config` dryRun 返回 **5 键** `{dryRun,config,validation,preview,intent}`；`intent` 还会**就地挂到 `preview.intent`**（仅当两者都真）；单表时服务端**自动补 `config.sheet`**（返回补过的那份）；失败 message = `errors.join('；')` + `details:{validation}` | `:669` |
| 10 | 明细过滤 = `q` + **`f.<字段>=<值>`**（键长必须 > 2）；`f.` 按**原始行**精确匹配（`hasOwnProperty` + `String()`），`q` 按**格式化后的显示值**小写包含 | `:781`、`:789` |

---

## 4. Java 侧落点

### 4.1 可直接复用的既有能力（这是本批最大的成本节省）

| 既有件 | vector-qa 用它做什么 | 对齐点 |
| --- | --- | --- |
| `core/embedding/EmbeddingService` | `embed.js` 的三个调用：`embeddingStatus()` / `embedTexts(texts, {cache:'read', stats})` / `verifyEmbeddingConsistency(text, vec)` | **签名已逐一对上**：Java 是 `embeddingStatus()`、`embedTexts(List<String>, Options(cache, progress, stats))`、`verifyEmbeddingConsistency(String, JsonNode)` ⇒ 只写适配层，不动内核。⚠ **V5 实测**：适配层不是一个类而是**三个**——`VectorQaEmbeddingPort`（**三方法**接口：`embeddingStatus` / `embedTexts` / `verifyEmbeddingConsistency`；⚠ 取消是 `VectorQaEmbed.Request` 上的 `BooleanSupplier shouldCancel` 入参、`enabled` 从 `embeddingStatus()` 读，**都不是端口方法**）+ `VectorQaEmbeddingAdapter`（默认实现）+ `VectorQaException`（`embed.js` 那个 `class VectorQaError extends Error`）。⚠ 端口存在的唯一理由是**语料**：E 段 79 例要在 golden 里逐字复现「第 N 次调用抛错 / 第 M 次调用后取消 / `stats` 的键序」，只有假实现能做到（生产实现会真打模型） |
| `core/text/SheetJsFormat` | ~~**xlsx** 走 `raw:false` 时的 SSF 格式化（**V2b**）~~ → **两条通道都用不到它**（V2b 实测，台账 **#229**） | 已有 9295 行 golden 零差异，但**vector-qa 一个也不调**：① `readCsv` 给 `XLSX.read` 传 `raw:true` ⇒ `finish_cell` 在类型识别之前就短路；② `readWorkbook` 两个调用**都不传 `raw`** ⇒ `make_json_row` 的 `raw = o.raw \|\| !hasOwnProperty(o,"raw")` 求值为 **true** ⇒ 走 `row[hdr[C]] = v`（原始值），SSF 同样不参与。⚠ 原估把「`raw`」当成同一个参数，其实**两条通道里它指的是不同调用的不同参数**（§5 D2 第 3 条已订正）。SSF 只在 2D-2 的 `parse-document` 渲染面（`sheet_to_csv` / `cell.w`）上用得到 |
| `core/text/JsNumbers` | `Number(v)` / `Number.isInteger` / `Number.isFinite` 口径 | `intParam`、`normalizeRunParams` 的 `intIn`/`numIn` 全靠它 |
| `core/text/UriEncoding` | `encodeURIComponent` 拼 `filename*` | `encodeComponent(String)` |
| `core/json/JsonValues` + `Json` | JS 真值/空白/数值序列化、键序保留 | `round4` 的 `-0.0`、`String(v).trim()` 表头、JSONL 键序。⚠ **V2a 实测**：CSV 的表头 trim 必须走 `JsonValues.jsTrim`（JS 宽空白集含 U+FEFF ⇒ 「双 BOM」那例第二个 BOM 是被 **trim** 吃掉的），而 `JsonValues.jsString` 对数字**不可用**（#222） |
| `core/text/JsUtf8`（**V2a 新增**） | 复刻 Node 的 `Buffer#toString('utf8')` | WHATWG 口径的逐字节状态机；⚠ **不能**用 `new String(bytes, UTF_8)`：代理区三字节 `ED A0 80` Node 给 **3** 个 U+FFFD、JDK 只给 **1** 个（台账 **#227**）。⚠ **V2b 实测：xlsx 通道没走到它**——POI 自己解 XML/BIFF 的内部编码，Java 侧拿到的已经是 `String`；`readWorkbook` 唯一的「文本旁路」是首字节分发落 `prn` 时把**原始字节**交给 `VectorQaCsv.parse`（那里走的是 `JsUtf8`，与 V2a 同一条路） |
| ~~`server/adapter/PoiXlsxTextExtractor` 的 `Grid`~~ → **✅ V2b 已提取** | xlsx 单元格建模（类型/值/格式/范围） | `private static final class Grid`（原 `:399`）已提成三个包级可见类：`SheetJsCell`（219 行，`exists` / `rawValue` / `rawNode`）/ `SheetJsRange`（150 行，`dimension` / `decode` / `guess` / `accept`）/ `SheetJsGrid`（172 行，`read` / `headerStrings` / `rawRows`），`PoiXlsxTextExtractor` 499 → **116 行**（只剩「渲染面」的编排）。✅ **2D-2 那套 docparse golden md5 一字未动**（`verify-goldens.sh` 实跑逐字节相同） |
| `core/error/ErrorCodes` | `REQUEST_TOO_LARGE` / `REQUEST_JSON_INVALID` | 已存在（`:71`、`:72`） |
| `server/web/NotPorted.capability` | POI 缺席时上传端点的**条件性** 501 | 沿用遗留收口轮的文案口径（「缺少运行期能力：…」） |
| `DataPaths` / `GraphBuilderProperties` | 数据根目录与配置绑定 | 新增 `vector-qa.*`（§11） |
| `AssetStore` 的原子写范式 | `writeJsonAtomic` / `writeFileAtomic` / JSONL | 同一套「临时文件 + `ATOMIC_MOVE`」，但要补 Node 的 `renameWithRetry(5)` 语义 |

### 4.2 新增类清单

**`graph-builder-core`（新包 `core/vectorqa/`，原计划 14 → **22 个类**，**V7 之后是 31 个 / 目标 31 个（已全部落地、未开工清零）**（已落地 = `core/vectorqa/` **28** 个 / **11022** 行 + 跨域的 `core/text/JsUtf8` 123 + `core/json/JsNumberNode` 142 + `core/json/JsObjectKeys` 118 = **11405 行**（⚠ **V8b 之后**的实测值：`VectorQaWorkerMain` 273 → **274**）；⚠ 比原计划 22 多出的 **9** 个全是**原计划里没有的类**）：V1a 4 + V1b 3 + V2a 3，另加 `core/text/JsUtf8`；**V2b 又加 `core/vectorqa/VectorQaBinaryFormats`（200 行）+ `core/json/JsNumberNode`（142 行）**；**V3a 又加 `VectorQaMaths`（384 行）+ `VectorQaDataset`（188 行）**；**V3b-1 又加 `VectorQaEquivalence`（370 行）+ `VectorQaRunParams`（327 行）+ `VectorQaChecks`（363 行，⚠ 只落地排序判定那半边）**；**V3b-2 又加 `VectorQaTextChecks`（420 行）+ `core/json/JsObjectKeys`（118 行）**；**V3b-3 又加 `VectorQaPairs`（1399 行）**；**V3b-4 又加 `VectorQaMatrixWriter`（157 行）+ `VectorQaCsvExport`（45 行，⚠ 只装 `csvCell`），并把 `VectorQaChecks` 从 363 行扩到 **1390** 行**；**V4 又加 `VectorQaEvaluate`（1013 行，对应 `evaluate.js` 的 161 行代码 ⇒ **≈6.3×**）**；**V5 又加 `VectorQaEmbed`（517 行，对应 `embed.js` 的 134 行整文件 ⇒ **≈3.9×**，是本工程**分母有意义**的批次里最低的一次）+ `VectorQaException`（135 行）+ `VectorQaEmbeddingPort`（62 行）+ `VectorQaEmbeddingAdapter`（52 行）**；**V6 又加 `VectorQaWorker`（321 行，`main(dir, runId)` 的全部业务）+ `VectorQaWorkerMain`（273 行，CLI 那一半）**；**V7 又加 `VectorQaDetailRows`（169 行，14 张明细表的「JSON 行 ↔ 具名 record」往返 + `display` 投影；⚠ **V8** 把 `jsonValue` 抽成包内 seam ⇒ **177 行**）**——⚠ 其中 `VectorQaEquivalence` / `VectorQaRunParams` / `JsObjectKeys` / `VectorQaMatrixWriter` / `VectorQaException` / `VectorQaEmbeddingPort` / `VectorQaEmbeddingAdapter` **七个**（另加 V6 的 `VectorQaWorker`，合计**八个**）是**原计划里没有的类**（前两个：原计划把等价 ID 四件套与运行参数归一都塞进 `VectorQaChecks`，实测 1061 行的 `checks.js` 拆成三个类才读得动；`JsObjectKeys`：JS 的 own-property 键序是**跨域**的通用问题，不该埋在 `core/vectorqa/` 里 ⇒ 落在 `core/json/`，⚠ 它**不属于 vector-qa**，第一个非 vector-qa 的调用方应当直接复用；`VectorQaMatrixWriter`：`openMatrixWriter` 原先被算在 `VectorQaChecks` 里，实测它的**字节级写盘契约**（BOM / CRLF / 表头逗号数 / `toFixed(6)` / `.tmp`→改名 / `abort`）与质检逻辑毫无关系、且是 V7 下载端点要直接复用的东西 ⇒ 单独成类）；（后三个：`VectorQaException`——原计划把 `embed.js` 的 `VectorQaError` 直接算在 `VectorQaEmbed` 里，实测它的 `code` / `statusCode` / `jsString()` 三件套是 **V6 的 worker 终态**与 **V7 的路由错误外壳**都要复用的东西 ⇒ 单独成类；`VectorQaEmbeddingPort` / `VectorQaEmbeddingAdapter`——原计划「只写适配层，不动内核」，实测**必须先把 `EmbeddingService` 抽成接口**才能让 E 段语料注入假服务，否则 79 例里那 34 例错误 / 取消 / 抽检路径一条也拍不出来）；（`VectorQaDetailRows`：原计划把「明细行 → 展示值」这半塞进 `VectorQaService` 的 `detailOf`，实测它要同时喂**三个**消费方——端点 12 的 `rows`、端点 13 的 CSV 导出、以及 `VectorQaDetailRowsTest` 那条「库内 `VectorQaCsvExport.detailCsv` 与库外 `VectorQaEvaluate.detailCsv` 必须逐字节相同」的 round-trip 断言 ⇒ 单独成类，否则那条断言的 oracle 就要在 server 测试里重新拼一遍列定义）；⚠ **未开工的到此清零**：`VectorQaWorkerMain` **已由 V6 交付**（且拆成 `VectorQaWorker` + `VectorQaWorkerMain` **两个**类——原计划只有一个，实测「业务」与「CLI」必须分开，否则 M 段那 52 例语料没法绕开 `argv` / `System.exit` 直调 `main`）；`VectorQaCsvExport` 由 V3b-4 建好外壳、**V3b-5 已补齐** `toCsv` / `DETAIL_COLUMNS` / `BY_ID_COLUMNS` / `pct` / `directionText` / `conflictText` / `evidenceText` 一族 ⇒ **V3b-5 零新类**；`VectorQaEvaluate` **已由 V4 交付**；`VectorQaEmbed` **已由 V5 交付**）**

| 类 | 对应 Node | 说明 |
| --- | --- | --- |
| `VectorQaIds` | `store.newId` / `validTaskId` / `validSubId` | `vq-<millis>-<6hex>`、`ts-` 前缀、runId 无前缀；两个防穿越正则逐字移植 |
| `VectorQaStore` | `store.js` 主体 | 目录布局、`task.json` 读写、列表（`createdAt` 倒序，字符串 `localeCompare`）、克隆、删除、TTL 与过期清理 |
| `VectorQaVectors` | `writeVectors` / `readVectors` | `vectors.f32`（Float32 **小端**）+ `vectors.index.json`（`{dim,count,texts}`） |
| `VectorQaJsonl` | `writeJsonl` / `readJsonl` | 明细行 |
| `VectorQaTexts` | `texts.js` | 默认配置、意图列识别、`normalizeConfig`、`validateConfig`、`validateIntent`、`intentSummary`、`splitCell`、`extractTexts`、`buildPreview`、`uniqueTexts`、`queryWarnings`、`withoutIds` |
| **`VectorQaSheet`** ✅V1b | `workbook.js` 的产物形状 | 工作表只读视图，保留「`rows` 可以整个不存在」与「行可以比表头短」两处 JS 形状；**V2a 又加了** `of(name, headers, rows)` 工厂与 `toJson()`（`null` 字段就是**没有这个键**） |
| **`VectorQaWorkbook`** ✅V2a | `workbook.js` 的 `{sheets}` 壳 + `summarizeSheets` / `getSheet` | 两个纯函数：摘要产物是 `{name, headers: filter(Boolean), rowCount}`（**没有 `rows` 键**，喂回本方法会抛）、按键名精确匹配且重名取第一个；`name` 为 `undefined` 时 JSON 里**整个键消失** |
| **`VectorQaCsv`** ✅V2a | `workbook.js` 的 `readCsv`（**语义在 `xlsx.js` 里**） | 577 行，逐层复刻 SheetJS 的四层：`readSync` 首字节分发 → `read_plaintext` → `parse_xlml` opening 嗅探 → `PRN.dsv_to_sheet_str`（`sep=` 前缀 / `guessSep` / `finish_cell` / range 生长 / `defval:''` 矩形化） |
| **`VectorQaTextFormatException`** ✅V2a | SheetJS 那十二条格式分支 | 带 `branch()` 的拒绝异常（`html` / `xlml` / `zip` / `cfb` / `biff` / `dif` / `rtf` / `dbf` / `lotus` / `utf16` / `png` / `tiff` / `wbId` / `eth`）⇒ V7b 的路由层靠这个 label 决定回什么错。⚠ **原计划「V2b 把 `zip` / `cfb` 两支改成转交 POI」已被证伪**（台账 **#231**）：Node 的 `readWorkbook` 在这两支上**同样失败**——`zip` 支交给 SheetJS 自己的 zip 解析（真 xlsx 会成功、坏 xlsx 抛），`cfb` 支交给 `parse_xlscfb`，**都不经过 `readCsv` 的那条路**；而 `readCsv` 因为 `type:'string'` 先 `bstrify`（把 `0xD0` 的 U+FFFD 重新按 UTF-8 编码成 `EF BF BD`），**永远到不了 `cfb` 支** ⇒ 两支保持「明确拒绝」是对的 |
| **`VectorQaEmbed`** ✅**V5** | `embed.js`（**整文件 134 行清零**） | **517 行**（≈3.9×）。`embedAll`（分段 100/段 + 断点续跑 + 维度守卫 + 缓存一致性抽检 + `meta` **十键**）/ `embedQueries`（恒按 `EMBED_SEGMENT_SIZE` 分段、**不写盘**、`meta` **四键**）/ `segmentHash`（⚠ 空值口径与 JS 逐字一致：`model` 为 null 时靠**字符串拼接**折成 `"null"` 而**不是** `"undefined"`；`texts` 里的 null 按 `Array.prototype.join` 折成**空串**）/ `segFile`（**包内私有**，`seg-000k.json` 的零填充 4 位命名）/ `EMBED_SEGMENT_SIZE=100`。⚠ 三处反向验证逼出来的收口：**删掉 `PARTIAL_DIR_NAME` 死常量**（与 `VectorQaStore.partialDir` 重复、全仓零引用）、**删掉 `numberOf`**（`configuredDim` 直接用 `JsonValues.jsNumber(status.get("dim"))`，缺键给 **NaN** 与 JS 模板插值同形，兜 0 就分叉了）、`VectorQaException.jsString()` 的**空 message 不带冒号**（`Error.prototype.toString()` 口径） |
| **`VectorQaException`** ✅**V5**<br>（⚠ **原计划里没有**） | `embed.js` 的 `class VectorQaError extends Error` | **135 行**。`code`（`EMBEDDING_DISABLED` / `EMBEDDING_CANCELLED` / `EMBEDDING_FAILED` / `EMBEDDING_DIM_MISMATCH` / `EMBEDDING_INCONSISTENT` **五个**）+ `statusCode`（HTTP 映射，两参构造器回落 `STATUS_DEFAULT`）+ `jsString()`（`name + ': ' + message`，⚠ **空 message 时不带冒号**）+ `isVectorQaError` 判据。⚠ **V6 的 worker 终态与 V7 的错误外壳都复用它** |
| **`VectorQaEmbeddingPort`** ✅**V5**<br>（⚠ **原计划里没有**） | `embed.js` 对 `EmbeddingService` 的**六个**调用面 | **62 行**接口：`status()` / `embedTexts(texts, options)` / `verifyConsistency(text, vector)` / `enabled()` / `cancel()` / `shouldCancel()`。存在的唯一理由是**语料可注入**（见 §7.1 的 E 段） |
| **`VectorQaEmbeddingAdapter`** ✅**V5**<br>（⚠ **原计划里没有**） | 端口的默认实现 | **52 行**，把**三个**方法逐一委托给既有 `core/embedding/EmbeddingService`。⚠ **尚未装配**：V5 零新 Bean、零新 SPI 注册 ⇒ `docs/04` 的 `@Bean` **19** / Bean 覆盖点 **17** 未变；真正注册成 Bean 是 **V7b** 的事 |
| **`VectorQaDataset`** ✅V3a | `checks.buildDataset` | 188 行。float32 读入 → **float64** 归一化，`items` / `names` / `records`；三条报错文案逐字照抄（`向量数据长度不一致：<len> ≠ <M> × <dim>` / `向量范数为 0：<text>` / `文本缺少向量：<text>`）。⚠ 两处 JS 形状：**范数累加先 float→double 再乘**（不是 double 直接乘 float）、`rowOf` 与 `names` 都是「后写覆盖值、先写占位」的 `put` 语义 |
| **`VectorQaMaths`** ✅V3a | `cosineToRows` / `cosineOfRows` / `normalizeVector` / `quantile` / `describeSorted` / `describeValues` / `makeFineHistogram` / `round4` / `histogramIndex` | 384 行，**数值红线全在这里**（§6）。内含 `Stats`（8 键，`toJson()` 是 **API 形状**：JSON 数字、NaN/Inf→`null`、`-0.0`→`0`）与 `FineHistogram` 两个值类型；常量 `EXACT_PAIR_LIMIT=30_000_000` / `HIST_BIN=0.02` / `HIST_BINS`（**从 `HIST_BIN` 算出来的**：`(int) JsNumbers.round(2.0d / HIST_BIN)`，对齐 Node 的 `Math.round(2 / HIST_BIN) - 1`；⚠ **不许写死成 `100`**，见 #235）/ `FINE_BINS=20001` / `FINE_SCALE=10000`。⚠ **`histogramIndex` 返回 `double` 不是 `int`**（Node 那侧是 `Math.min(Math.floor(x/bin), bins-1)` 后直接进 JSON），夹取上下界都在 double 上做 |
| **`VectorQaEquivalence`** ✅V3b-1<br>（⚠ **原计划里没有**） | `equivalenceIndex` / `groupOf` / `parseEquivalenceText` / `suggestEquivalenceByName` | 370 行，等价 ID 四件套 + `Parsed` / `Group` / `Suggestion` 三个值类型 + `UNKNOWN_IDS_SHOWN=20` / `UNKNOWN_IDS_MORE=" …"` / `WARNING_SINGLE_ID` 三条文案。⚠ `suggestEquivalenceByName` 有 **两个重载**（`JsonNode` 与 `List<VectorQaTexts.IdRecord>`），产物必须一致（`typedEntryMatchesJsonEntry` 钉住）；`groupOf` 返回的是索引里**同一个** `Set` 对象（共享 ⇒ 改一个组等于改索引） |
| **`VectorQaRunParams`** ✅V3b-1<br>（⚠ **原计划里没有**） | `normalizeRunParams`（含内嵌的 `intIn` / `numIn` / `pick`）/ `splittableColumns` | 327 行，`RunParams`（**15 字段按 Node 对象字面量序**）/ `Result` + `PARAM_KEYS` + 五条 `ERROR_*` 文案。⚠ 三处要命口径：`intIn` 与 `numIn` 对 `null` / `''` / boolean 的处理**相反**；越界一律**回落默认值**而不是夹取；`minQueries` 的默认值**就是 `null`**（⇒ `intIn` 的 `fallback` 必须显式装箱，见台账 **#240**）。`pick` 的过滤方向是**配置 → 入参** ⇒ 产物顺序恒为字段序（红线 #18） |
| **`VectorQaChecks`** ✅V3b-1 + ✅**V3b-4** | **V3b-1 落地**：`AGGREGATES` / `STATUS_LABELS` + 四个 `STATUS_*` / `nearestCombos` + `Combo` / `rankIds` + `Scored` + `Ranked` / `compareFor`（Node 侧**模块私有** ⇒ Java 只能 `private`）/ `judge` + `Verdict` / `topList` + `TopEntry`；**V3b-4 补齐**：`runChecks`（`checks.js:371–658`，**288 行**，十项明细 + `summary` 八键 + `details` 十一张表）的**三个重载**（两参 / 四参 / **五参带 `exactPairLimit`**，⚠ 第五参是**只为对拍开的缝**、生产路径恒传 `VectorQaMaths.EXACT_PAIR_LIMIT`）+ **21 个 record** + `SEVERITIES` / `SEVERITY_LABELS` / `METHOD_EXACT` / `METHOD_HISTOGRAM` 四个常量面 + `jsCompare` / `isTruthy` / `orEmpty` / `countTrue` / `nullableNumber` 五个 JS 语义件 | 363 → **1390 行**。⚠ 五处「照抄才对、修正就错」：`max` / `maxJ` **冻在条目创建那一刻**；ID 平票兜底是 **UTF-16 码元序**（`String.compareTo`，不是 `Collator`）且**压过** Map 插入序；`compareFor('vote')` 的 `\|\|` 对 **0 / -0 / NaN 都短路**；`judge` 的 `-0 === 0` 判「无法区分」而 **NaN 落「误判」**；`topList` 的 `slice(0,-1)` 是「**去掉末尾一条**」（Java 的 `subList` 直觉写法会抛）。⚠ V3b-4 又加**七处**同类口径：`s > intraMedian` 在 median 为 **null** 时比的是 `s > 0`（JS 把 null 折成 0）而**不是**跳过统计；`kindOf.get(column) \|\| column` 的空串退回（⚠ 归一后**不可达**，纯防御）；`rate` 与 `belowMin` 都是 **JS 真值判据**（**0 也算假**）；离群分级用 `round4` **之后**的 gap、两级三元链都是 `>=`，而排序比较器必须 `jsCompare`（NaN→0）**不能** `Double.compare`；`looWrong` 是**三态**（key = `id + NUL + text`）、`inLooWrong` 只数**严格 true**；`summary.pairs` 的 `ids` 在**最前**（11 键）而 `outliers[]` 的三个派生键恒在**最后**（Node 是事后赋值 ⇒ Java 用 `OutlierDraft` 中间态）；`details.loo` 是**按查询列分段**的 flatMap、不是主循环原始序 |
| **`VectorQaPairs`** ✅V3b-3 | `buildPairs`（`:669–:806`）/ `summarizeJudged`（`:809`）/ `byIdAccuracy`（`:831`）/ `idTierOf`（`:853`）/ `idTierLabel`（`:860`）/ `idHealth`（`:868`）/ `wrongByRank`（`:890`）+ `TIERS` / `TIER_LABELS` / `DIAGNOSES` / `EVIDENCE_TYPES` / `EVIDENCE_LABELS` / `MAX_EVIDENCE=10` / `SHARED_TEXT_MIN_IDS=3` / `ID_TIERS` / `MAX_CONFUSED_WITH=3` 九组常量 | **1399 行**，**≈237 行 Node ⇒ ≈5.9×**。十四个 record（`LooRow` 21 键 / `PairRow` 18 键 / `Evidence` 12 键 / `SharedText` / `Conflict` / `PairSide` / `PairsSummary` / `Pairs` / `JudgedSummary` / `WrongByRank` / `IdAccuracy` / `ConfusedWith` / `IdHealthRow` / `IdTiers` / `IdHealth`）+ `Judged` / `Identified` 两个鸭子类型接口 + 四个比较器。⚠ 七处「照抄才对」：`_sort` 是第 19 个键、排完序被 `delete` ⇒ **不进产物**，而 `aPairs` / `bPairs` 先写 0 再赋值 ⇒ **键位不动**；`ab` / `ba` 只有 4 键（内部的 `problems` / `rate` / `lowRate` 不出现在产物里，`rate` 以 `maxRate` 这个**别的键名**单独出现）；`topkHits` 是**夹在中间**的条件键（`accuracy` 之后、`meanMargin` 之前）；`idHealth().tiers` 的键序是常量 `ID_TIERS` 而**不是**出现顺序，`lowAccuracyPct` 由展开语法追加在**最后**；`idTierLabel` 的 `low` 是**模板串**、内插走 JS 数字串（`50.0` → `50`、`1e21` → `1e+21`）；`summarizeJudged` 的三个比率是**裸除法不过 `round4`**，而 `byIdAccuracy` 的 `accuracy` / `meanMargin` **都过**；`wrongByRank` 的 `beyondTopK` 门槛是 `max(2, topK)` ⇒ `topK=1` 时 `withinTopK` **恒 0**。⚠ **台账 #249**：`buildPairs` 有**隐式前置条件**——conflict 段的 `ka.join("/")`（`checks.js:765`）要求 `bestOtherId` 非空时 `bestOtherKinds` 必须非 `null`，否则 Node 抛 `TypeError`、Java 必须同样抛 **NPE**（H 段两条 throws 用例钉住），**不许**兜成空串。⚠ **没用 `JsObjectKeys`**：本段所有「键来自用户数据」的容器在 Node 侧都是 `Map`（恒插入序），唯一的普通对象 `idHealth().tiers` 键来自常量 ⇒ 全用 `LinkedHashMap` 就够 |
| **`VectorQaMatrixWriter`** ✅V3b-4<br>（⚠ **原计划里合在 `VectorQaChecks` 内**） | `openMatrixWriter`（`:347–:361`，**模块私有**） | **157 行**。`row` / `close` / `abort` 三个动作：BOM **只在文件开头一次**、行尾恒 **CRLF**、前两行表头是「**两个**空单元格 + 每个条目一列」（⚠ 台账 **#252**：一度写了**三个**前导逗号 ⇒ 整张表列错位而不抛异常）、相似度恒 `JsNumbers.toFixed(x, 6)`（⚠ `String.format` 在中点上给出另一半：`0.1234565` 必须是 `0.123456`；`(-0).toFixed(6)` 是 `0.000000` 而 `(-1e-9).toFixed(6)` 是 `-0.000000`）、**先写 `.tmp` 再 `ATOMIC_MOVE` 改名**（`abort()` 删 tmp，`runChecks` 主循环抛错时走这条 ⇒ 正文件永不落地）。格式对齐 v0.1 的 `similarity_matrix.py` |
| **`VectorQaCsvExport`** ✅V3b-4 + ✅**V3b-5** | `csvCell`（✅ V3b-4）/ `toCsv` / `pct` / `directionText` / `conflictText` / `evidenceText` / `DETAIL_COLUMNS` / `BY_ID_COLUMNS`（✅ **V3b-5 全部落地**） | 45 → **668 行**（V3b-5 新写 **623**）。`csvCell` 与矩阵写盘共用同一份转义口径：只有命中 `["` + 换行 + 回车 + `]` 才整体加引号、内部引号翻倍，空串**原样**不加引号。⚠ 类名**不能**叫 `VectorQaCsv`——见下面那一行 |
| **`VectorQaTextChecks`** ✅V3b-2 | `textChecks`（`:900–:976`）+ `PLACEHOLDER_RE`（`:27`） | 420 行，**≈78 行 Node ⇒ ≈6.9×**（本工程目前最高）。八个 record（`Result` / `Summary` / `MissingRow` / `MissingCount` / `ThinRow` / `ThinSummary` / `PlaceholderRow` / `PlaceholderSummary`）+ `shortLabel` + 七个 `REASON_*` / `LABEL_*` 文案常量。⚠ 六处「照抄才对、修正就错」：`fieldMissing` 的行序是**字段优先**、缺失判据是**真值**（`0` 算缺失、负数算有）；`otherTexts` 数的是**全部**文本条数（名字里的 "other" 是误导）；`kindOf` **后写胜**且**只经占位词行可观测**；占位词行**无条件**产出、**不过** `thinSet`、**先于**文本扫；长度是 **UTF-16 码元数**（代理对算 2）+ **严格 `<`**；命中列取 `t.fields` 的**第一个**（不是 config 序）。⚠ `short` 是 Java 保留字 ⇒ 组件名 `shortRows`、JSON 键仍是 `short`；`records == null` 必须**抛 NPE**（对齐 Node 的 `TypeError`），不许兜成空表 |
| **`core/json/JsObjectKeys`** ✅V3b-2<br>（⚠ **原计划里没有**，且**不属于 vector-qa**） | —（JS 隐式行为：`OrdinaryOwnPropertyKeys`） | 118 行。JS 对象**自有属性键**的枚举顺序：**数组索引键先出并按数值升序**、其余保插入序、去重；`isArrayIndex` = 全数字 + 无前导零（`"0"` 本身除外）+ ≤ `MAX_ARRAY_INDEX = 2^32-2`（规范**刻意排除** `2^32-1`）+ 长度上限 10（防 `parseLong` 抛）。两个重载：`order(Collection<String>)`（对 `null` 兜底）/ `order(Map<String,V>)`。**为什么必须有**：`JSON.stringify` 按这个顺序写键，而 Jackson 的 `ObjectNode` 一律保**插入序** ⇒ 键集来自**用户数据**时必然分叉（台账 **#236** 的纪律 12 只解决了语料侧） |
| **`VectorQaEvaluate`** ✅V4 | `evaluate.js`（**172 行整文件**，其中 **161 行代码**） | **1013 行 ⇒ ≈6.3×**。`parseTestset`（`:21–:54`）/ `runEvaluate`（`:62–:130`）/ `rejectionSweep`（`:133–:161`）/ 它自己那份 `DETAIL_COLUMNS`（`:163–:170`，**3 张表 / 35 列**：oos 15 / oosById 11 / oosReject 9）+ `COLS` / `ID_SEP` 两个模块私有常量。十个 record（`TestRow` / `Testset` / `TestsetStats` / `EvalRow` / `RejectRow` / `Rejection` / `EvalSummary` / `EvalDetails` / `EvalResult` / `Opts`）+ **`Rejectable` 一个接口**（`rejectionSweep` 只读 `top1Score` 与 `status` ⇒ `EvalRow` 与测试夹具都能实现它）。⚠ 六处「照抄才对」：① `oosById` = `C.BY_ID_COLUMNS.concat([['topkHits', '前k名命中']])` ⇒ Java 侧 `oosByIdColumns()` 直接 `addAll(VectorQaCsvExport.BY_ID_COLUMNS)`、**前 10 列是同一批 `Column` 实例**（`isSameAs` 钉住），且**不需要** `lift`（行类型同为 `IdAccuracy`，这正是它与 `looById` 的区别）；② `top1Score` 是**第一名 ID 的最高余弦**（`.max`）而**不是**聚合分 ⇒ 缺省与 `topkMean` 下全等、**`vote` 下分道扬镳**；③ `f1` 的 `precision` 走**真值**判断（`precision ? round4(2pr/(p+r\|\|1)) : 0` ⇒ `p = 0` 与 `p = null` **都**给 0）；④ `expectedIds` 的 `split(ID_SEP)` 要 **`-1`** 语义（省略 limit 会吃掉尾随空串）；⑤ `Testset` 有**两种形状**（缺 `query` 列时早退成 **4 个键**，`sheet` / `stats` 是 `undefined` ⇒ Java `null`；正常支 **6 个键**），而 `EvalRow` 负样本 **17 键** / 正样本 **21 键**、`excludedExpected` **紧跟** `rank`；⑥ `bestF1` 用 `reduce((a, b) => b.f1 > a.f1 ? b : a)` ⇒ **并列取第一个**（严格大于）。⚠ `toCsv` **不在本类**（Node 侧走 `C.toCsv`）⇒ `detailCsv` 委托 `VectorQaCsvExport.toCsv`，为此把 `joinTopk` 由 `private` 放宽成**包内可见**（**刻意**，测试类两侧都钉）。⚠ **没用 `JsObjectKeys`**：`unknown`（`Map`）与三张明细表（常量键序）都不需要 own-property 排序 |
| ~~`VectorQaCsv`~~ **`VectorQaCsvExport`** ✅**V3b-5 已交付** | `toCsv` / `csvCell` / `DETAIL_COLUMNS` / `BY_ID_COLUMNS` | 导出列定义（**含每列的 getter 函数**）与 BOM+CRLF 拼装，**实测 668 行**。⚠ `DETAIL_COLUMNS` 是 **11 张表 / 101 列**（原写「十张」是把 `BY_ID_COLUMNS` 的 **10 列**混成了表数）；Java 侧用 `Column` record 的 `get` / `plain` **恰有一个非空**承接 Node 的 `c.length > 2`，`looById` 靠私有 `lift` **抬**共享的 `BY_ID_COLUMNS`（不抄第二份）。⚠ **V3b 必须改名**：`VectorQaCsv` 这个名字 **V2a 已用于 `readCsv`**（读入方向），而这里是**导出**方向，两者语义相反、绝不能混 |
| **`VectorQaWorker`** ✅**V6**<br>（⚠ **原计划里没有**，与 `VectorQaWorkerMain` 拆成两个类） | `worker.js` 的 `main(dir, runId)`（`:26–:77`）+ `send`（`:22–:24`） | **321 行**。读任务目录 → 跑 checks/evaluate → 写十一张明细与终态；**不注入任何模型客户端**。⚠ **四个进程级钉子落成 `Options` 的四个接缝**：`process.pid` → `pid()`、`process.send` + `process.connected` → `channel()`、被 monkeypatch 的 `writeJsonAtomic` → `onRunWrite()`、`Date.now()` → `millis()`（⚠ 与 store 的时钟**刻意分开**）⇒ M 段 **52 例**因此进得了 golden |
| **`VectorQaWorkerMain`** ✅**V6**（⚠ **V8b** 改注释 ⇒ **274 行**） | `worker.js` 的 `if (require.main === module)` 那半（`:79–:103`） | **273 行**。`argv` 解析 + 三个退出码 **0 / 1 / 2** + `{type:'done'}` / `{type:'error'}` 两条 IPC 消息 + `failed` 终态兜底（内层 `catch` 是**空块**）+ 父死子亡看门狗。⚠ `ERROR_USAGE` 那句文案照抄 `node tools/vector-qa/worker.js`（是给人看的**复现命令**，不许「就地更正」）；⚠ 看门狗必须**启动时一次性**抓 `ParentRef(pid, startedAt)`——父死后本进程被 reparent 到 PID 1，事后再问 `parent()` 恒拿到 init ⇒ 永不触发（台账 **#263**） |

**`graph-builder-server`（原计划 10 个类 + 2 个 SPI ⇒ **V7 之后实测 16 个 vector-qa 类 + 2 个 SPI**（⚠ **V8d 再加 1 个** `server/web/VectorQaOptionsFilter` ⇒ **17 个**）：**V2b** 落地 1 SPI + 1 adapter + 1 装配类、**V6** 落地 1 SPI + 2 adapter、**V7** 落地 **11 个新类**（`VectorQaRouter` / `VectorQaController` / `VectorQaRouteContext` / `VectorQaHttpRequest` / `VectorQaHttpResponse` / `VectorQaQuery` / `VectorQaService` / `VectorQaJobRegistry` / `VectorQaMaintenance` / `VectorQaLogSink` / `VectorQaRouteException`）并把 V6 的三个类各扩了一截，另从 `PoiXlsxTextExtractor` 提出 3 个包级类。⚠ 原计划的 **10 个类里有 3 个被证伪**：`VectorQaBodyLimitFilter` / `VectorQaEmbedRunner` / `VectorQaRunLauncher`，理由逐条写在下面那张表里；多出来的 6 个是「HTTP 一面」的必需件——Node 靠 `req` / `res` 两个对象随手拿到的东西，Java 侧必须自己定义形状才能在**不启动 Servlet 容器**的前提下对拍）**

| 类 | 说明 |
| --- | --- |
| **`server/web/VectorQaController`** ✅**V7**（⚠ **V8c** 修注册路径、**V8d** 抽出 `urlOf`） | **104 → 119 → 124 行**（⚠ 与原计划不同：它**不是**路由表，只是**Servlet 皮**——`read`（拼 `getRequestURI()` + `?` + `getQueryString()`、读干请求流；⚠ **V8d** 把这段拼法抽成 `urlOf(request)`，与 `VectorQaOptionsFilter` 共用同一份）/ `write`（状态码 + 头的**插入序** + `Content-Length` + `flushBuffer`）/ `dispatch`（`@RequestMapping({"", "/**"})`，⚠ **相对**类级前缀写——两级 `@RequestMapping` 是**拼接**不是覆盖；⚠ V7 原写 `{"/api/vector-qa", "/api/vector-qa/**"}` ⇒ 拼出双前缀、真机 19 个端点**全 404**，V8c 已修、台账 **#276**；`handled == false` 时**什么都不写**、交回宿主）三面。19 条映射规则在 `VectorQaRouter` 里；注册路径由 `VectorQaControllerMappingTest` 钉住） |
| ~~`server/web/VectorQaBodyLimitFilter`~~ ❌**V7 证伪、没做** | ⚠ **原计划错了**：20MB 上限**必须**留在 `VectorQaRouteContext.body()` 里，因为 Node 的 `parseBody` 是「**先把 chunk 全累积、再判长度**」——`bodyOver20MbIs413` 与 `bodyChunksAfterTooLargeAreIgnored` 两例钉的就是这个次序（超限之后**继续来的 chunk 一律忽略**，而不是断流）。挪进 Servlet `Filter` 会变成「读之前就拒」⇒ 与 golden 分叉。既有的 `BodyLimitFilter` **一行没改**（它只拦 `/api/org-graph/`） |
| **`server/web/VectorQaOptionsFilter`** ✅**V8d**（⚠ 原计划里没有这一批，是宿主机复验 V8c 时撞出来的） | **108 行**，`extends OncePerRequestFilter`：`OPTIONS /api/vector-qa/**` 的**唯一出口**——在进 `DispatcherServlet` **之前**就把这一发交给 `VectorQaRouter`，对位 Node `routes/vector-qa.js:973` 那个「在 `parseBody` **之前**就 `writeHead(204, 三条 CORS 头)` + `end()`」的短路。⚠ **为什么非得有个 Filter、controller 不够**（两条都实测过）：① 方法级 `@RequestMapping` **不写** method 列表时，spring-webmvc **6.1.14** 的 `RequestMethodsRequestCondition.getMatchingCondition` 有一条硬编码（`methods.isEmpty() && "OPTIONS".equals(method) && dispatcherType != ERROR` ⇒ **返回 null**）⇒ `handleNoMatch` 把这一发交给 Spring 自己的 `HttpOptionsHandler`，答 **200 + `Allow` + `Accept-Patch:`**，`dispatch` **一次都不跑**（⚠ `getHandler` 返回的**也是** `HandlerMethod` ⇒ 只断 `isInstanceOf(HandlerMethod.class)` 是**假保险**，V7–V8c 绿了三轮）；② 写全 method 列表**能**进 `dispatch`，但 `FrameworkServlet.doOptions` 在 `processRequest` 之后还有一步「响应里**没有** `Allow` 就再跑一遍 `HttpServlet.doOptions`」⇒ 被补一条 `Allow`，违反「**正好三条头**」。四条口径：**不抄一份头**（状态码与三条头全部来自 `router.handle` 的捕获结果，再由 `VectorQaController.write` 誊回容器）/ **不读请求体**（`optionsRequest()` 的 `body` 恒 `null`）/ **只拦这一条前缀**（`shouldNotFilter` 双重把关，判定与 router 同口径：未解码的 `getRequestURI()`、不剥 `context-path`）/ router 说不管就 `chain.doFilter` 交回宿主（= Node 的 `return false`）。⚠ 它顺带绕开了 Spring 的 CORS 层 ⇒ **台账 #277 / §12 的 R10 关闭**（跨域真预检也是 204 + 三条头；同源部署 ⇒ **不配** allowed origins）。⚠ 装配成 `GraphBuilderServerConfiguration` 的**第 27 个** `@Bean @ConditionalOnMissingBean`（Bean 名 `vectorQaOptionsFilter` = 覆盖点，只依赖 `VectorQaRouter`）；**宿主若覆盖它，`OPTIONS` 会退回 200 + `Allow`**（`04-integration-guide.md` §4、`../V9-host-runbook.md` §10）。回归钉 `VectorQaOptionsFilterTest`（**9 例 / 310 行**）+ 反向验证 **8 处全 RED**，见 §7.2 末段与 `03-parity-testing.md` **§3.42** |
| **`server/service/VectorQaService`** ✅**V7** | **1380 行**：19 个端点的业务半（上传解析、配置校验、意图、等价组、发起运行、明细分页与过滤、两个 CSV 下载）。⚠ 两个下载端点返回 **`VectorQaRouter.RAW` 哨兵**告诉路由「响应我已经自己写完了，别再套 `{success,data}` 外壳」 |
| **`server/service/VectorQaJobRegistry`** ✅**V7**（⚠ **V8b 扩到 1202 行**：加 `cancelAllInFlight()`；⚠ **V8f 扩到 1265 行**：给它加**逐 job 认领** + `releaseClaims`；⚠ **V8g 扩到 1280 行**：把「认领」与「逐个取消」并进**同一次**持锁） | **1135 → 1202 → 1265 → 1280 行**：双单并发队列（向量化 / 计算子进程各一条，全局串行）、`position`、`deleting`、`activity`、取消、重启恢复（`reconcileAll`）、`prune`。⚠ **原计划的「刻意不是 Bean」被推翻**：它是 `@Bean @ConditionalOnMissingBean`，因为①`VectorQaMaintenance` 要注入它、②宿主换掉 `vectorQaWorkerLauncher` 时整条队列语义要跟着走、③对拍夹具要**直接构造一份**（不经过 Spring）⇒ 必须是可替换的 Bean。Bean 名 `vectorQaJobRegistry` 是覆盖点。⚠ **V8f 起 `cancelAllInFlight()` 的互斥靠 `EmbedJob` / `RunJob` 上的 `volatile boolean shutdownClaimed`**（认领到的才取消 / 才等 `exited` 闩 / 才计数，没认领到的立刻返回 0）⇒ 两条关停路径同一毫秒并发时日志只打一行；⚠ **刻意不是**「只取消一次」的一次性闸门（见 §7.2 的 V8f 段与 `03-parity-testing.md` §3.45、台账 #284）；⚠ **V8g 起「认领」与「取消」必须在**同一次** `synchronized (lock)` **里**：拆成「锁内认领 + 锁外取消」就会让「取消活跃那条 ⇒ waiter 清 `runActive` ⇒ `pumpRuns()` 提起排队那条」插进来 ⇒ 关停期间**白起一个子进程**、盘上却停在 `queued`（见 §7.2 的 V8g 段与 `03-parity-testing.md` §3.46、台账 #286）；⚠ 但 `await(active.exited, KILL_WAIT_MILLIS)` 与升级 SIGKILL **刻意留在锁外**（挪进去 = **自锁**，实测 5 红、整类 81.32 s） |
| ~~`server/service/VectorQaEmbedRunner`~~ ❌**V7 证伪、没做** | 向量化作业的**执行体**收进了 `VectorQaJobRegistry`（`startEmbed` / `pumpEmbeds` 两个私有方法 + `EmbedJob` 内部类）：Node 侧本来就没有独立的 runner，`routes/vector-qa.js:444` 的 `pumpEmbeds` 与队列是**同一个闭包**里的东西，拆成两个类反而要在两边各存一份状态 |
| ~~`server/service/VectorQaRunLauncher`~~ ❌**V7 证伪、没做** | 同上：拉起 worker / 收进度 / `finalizeRun` 三件事都在 `VectorQaJobRegistry` 里（`startRun` / `RunJob` / `finalizeRun`），真正的「怎么起进程」早在 **V6** 就抽成了 `VectorQaWorkerLauncher` SPI ⇒ 再加一个 Runner 层就是空壳 |
| **`server/service/VectorQaMaintenance`** ✅**V7**（⚠ **V8b 扩到 178 行**：装/摘 shutdown hook + 关停时取消作业；⚠ **V8f 扩到 188 行**：两处「天然幂等」的假 javadoc 据实纠正；⚠ **V8h 扩到 296 行**：「关停轮次闩」——后到那一路必须 join 先到那一路的完整一轮（含日志语句）才返回，否则那行会写进已被 Spring 停掉的 logback） | **86 → 178 → 188 → 296 行**：启动全量 `reconcileAll`（= reconcile + prune，对位 Node 的 `listTaskIds().forEach(…); prune();`），之后每小时一次 `prune`；**自建 daemon `ScheduledExecutorService`**，不用 `@EnableScheduling`（那会改宿主上下文）。⚠ **V8b 起它是「父死子亡」双保险里父进程那一重的落点**：`start()` 装 `vector-qa-shutdown` hook（**显式 `setDaemon(false)`**）、`stop()` **先**取消在跑与排队的作业（走 `VectorQaJobRegistry.cancelAllInFlight()`）**再**关定时器**最后**摘 hook ⇒ `destroyMethod` 与 JVM hook **两条路都覆盖**；详见 §7.2 的 V8b 段与 `03-parity-testing.md` §3.40。⚠ **V8f 起「两条路都覆盖」这件事有了并发代价**：真机 SIGTERM 下两路**同一毫秒并发**，而 `cancelTaskWork` 对活跃运行**不清** `runActive` ⇒ V8b 那条「第二路一无所获」的不变式**是假的**（互斥改由 `VectorQaJobRegistry` 的**逐 job 认领**保证）；⚠ `cancelInFlight()` **刻意不走 `synchronized`**（抢 `this` 监视器会让后到那一路阻塞着等前一路 5 s + 5 s ⇒ 关停墙钟翻倍），**别改成 `synchronized`「顺手去重」**；详见 §7.2 的 V8f 段与 `03-parity-testing.md` §3.45、台账 #284 |
| **`server/spi/WorkbookReader`** ✅V2b | `{name, headers, rows}` 的 AOA 读取接口（42 行，**只管 xlsx**：CSV 通道 V2a 已在 core 里落地、零依赖，不需要 SPI） |
| **`server/adapter/PoiWorkbookReader`** ✅V2b | 默认实现（92 行），复用 `SheetJsGrid`；⚠ **不复用 `SheetJsFormat`**（#229：`readWorkbook` 走 `make_json_row` 的 `raw` 支，SSF 不参与）。入口先过 `VectorQaBinaryFormats.isPoiReadable(label)` 守卫（只放行 `zip` / `cfb` / `biff` 三个 label），其余分支抛 `VectorQaTextFormatException`；`null` 入参由 `Objects.requireNonNull` 折成 NPE（与 Node 的 TypeError 对齐）。装配在**独立的** `WorkbookReaderConfiguration`（`@ConditionalOnClass(XSSFWorkbook.class)`），没并入 2D-2 的 `PoiDocumentExtractorConfiguration` |
| **`server/spi/VectorQaWorkerLauncher`** ✅**V6**（**V7 扩到 148 行**） | 计算作业的启动/取消/进度接口（95 → **148 行**：V7 补 `Run` 面的 `awaitExited(millis)` / `exit()` / `terminate()` / `destroy()` / `cancel()`，因为 `VectorQaJobRegistry` 要「SIGTERM → 等 5 s → SIGKILL」两级升级，而 V6 只有 `await()` 与 `cancel()`）。⚠ 三个常量住在这里而不是实现里：`STDERR_CAPTURE_CHARS = 4096` / `KILL_WAIT_MILLIS = 5000` / `Listener` 内嵌接口 ⇒ 两个实现共用同一套口径 |
| **`server/adapter/ForkedJvmVectorQaWorker`** ✅**V6**（**V7 扩到 416 行**、**V8b 418 行**） | 默认实现（371 → **418 行**：V7 补 `sentSignal` 记录与 `signal(name, forcible)` 的「对已退出进程发信号是空操作」口径）：`ProcessBuilder` fork 一个 JVM 跑 `VectorQaWorkerMain`（§5 D1）。⚠ 三处实测偏差见 §5 D1 的表注 |
| **`server/adapter/InProcessVectorQaWorker`** ✅**V6**（**V7 扩到 131 行、V8 修竞态后 139 行**） | 备选实现（109 → **131** → **139 行**：V7 补同一个 `Run` 面，⚠ `terminate()` 与 `destroy()` 在它是**同一个动作**——线程杀不掉，只能 `interrupt()`）：同进程直调 `VectorQaWorkerMain.run(dir, runId)`（宿主禁止 fork 时用）。⚠ **只作对拍夹具与退路，不作生产可选项**——两处退化（Key 隔离从结构性保证退成约定、取消没有 SIGKILL 兜底）写进了 Javadoc |
| **`server/web/VectorQaRouter`** ✅**V7** | **393 行**：`PREFIX` / `MAX_BODY_BYTES` 两个常量 + 19 条 `Route` 映射表 + `matchRoute`（method 相同**且**段数相等，`:param` 段吃任意值）+ WHATWG 口径的**最小 URL 解析**（`parseUrl` / `removeDotSegments` / `validHost` / `isHex`）+ `OPTIONS` 短路（**在匹配路由之前**就 204 + 三条 CORS 头）+ 统一的成功外壳 `envelope` 与错误外壳 `sendError` + **`RAW` 哨兵**。⚠ `Content-Type` 的字面量是 `application/json;charset=utf-8`（分号后**无空格**），与导出 CSV 那条 `text/csv; charset=utf-8`（**有空格**）**不同**，两个都在 golden 里逐字比 |
| **`server/web/VectorQaRouteContext`** ✅**V7** | **87 行**：`param` / `query` / `response` 三个访问器 + `body()`（**只解析一次**、20MB 上限 → 413 `REQUEST_TOO_LARGE`、空体兜成 `{}`、解析失败 → 400 `REQUEST_JSON_INVALID`）。⚠ 20MB 上限住在这里而**不是** Filter，理由见上面 `VectorQaBodyLimitFilter` 那一行 |
| **`server/web/VectorQaHttpRequest`** ✅**V7** | **38 行**：`{method, url, hostOrLocalhost, body}` 四面的不可变记录。⚠ **存在的唯一理由是对拍**：golden 的 182 例要能在**不启动 Servlet 容器**的前提下回放 ⇒ 必须有一个与 `HttpServletRequest` 无关的入参形状（`url` 存的是**未解码原文**，正是路由要的那一面） |
| **`server/web/VectorQaHttpResponse`** ✅**V7** | **88 行**：`writeHead(status, headers)` / `end(bytes)` / `headersSent()` 的**捕获式**实现（头的插入序用 `LinkedHashMap` 保住）。生产侧由 `VectorQaController.write` 把它誊回真的 `HttpServletResponse` |
| **`server/web/VectorQaQuery`** ✅**V7** | **120 行**：`URLSearchParams` 口径的查询串解析（`application/x-www-form-urlencoded` 的百分号解码与 `+` 转空格、同名多值取第一个、`get` 缺键给 `null` 而不是空串） |
| **`server/service/VectorQaRouteException`** ✅**V7** | **89 行**：`fail(code, message[, statusCode])` 工厂 + `Known` 记录 + `knownOf(Throwable)` 的「认 `statusCode` 是不是整数」判据。⚠ Node 的 `fail` 第三个实参**缺席时落 JS 默认值 500**，Java 侧用重载复刻（`DIM_MISMATCH` 那四个抛出点都不传 ⇒ 实测 **400** 而不是 500，台账 **#260**） |
| **`server/service/VectorQaLogSink`** ✅**V7**（⚠ **V8e 扩到 84 行**：生产出口从 `System.Logger` 换成 SLF4J；⚠ **V8h 扩到 99 行**：据实补上「换了门面也**不**保证接收方那一刻还活着」那条边界） | **60 → 84 → 99 行**：`info` / `error` 两个方法 + `stackTraceOf`。⚠ 存在的理由是 golden 要**逐字比日志行**（`maintenancePrunesExpiredAndLogsOneLine` 钉的就是「**一行**」）。⚠ **V8e 之前生产侧 `VectorQaLogSink.SYSTEM` 转给 `System.Logger`**：JDK 内建的 `LoggerFinder` 把 `System.Logger` 接到 JUL 上，而 `LogManager$Cleaner` 会在 JVM 关停时刻 `reset()` 掉所有 JUL handler ⇒ 关停日志静默丢失 ⇒ **V8e 换成 SLF4J**；⚠ 但 **V8h 证明「换门面」只解决了一半**——`logging.register-shutdown-hook` 缺省 `true` ⇒ `LoggerContext.stop()` 排在 Spring `SpringApplicationShutdownHook` 的第 ③ 步，而 `destroyMethod` 跑在第 ① 步里面 ⇒ **接收方自己也会在关停途中被停掉**，顺序得由 `VectorQaMaintenance` 的「关停轮次闩」保证（见 §7.2 末段） |
| **`core/vectorqa/VectorQaDetailRows`** ✅**V7** | **177 行**（V7 落地时 **169**，**V8** 把 `jsonValue` 从 `private static` 抽成**包内 seam** ⇒ +8 行注释）：14 张明细表的「JSON 行 → 具名 record」往返（库内 11 张走 `VectorQaCsvExport.DETAIL_COLUMNS`、库外 3 张走 `VectorQaEvaluate.DETAIL_COLUMNS`，两张表的表名**互不相交**所以能合成一张 `FACTORIES`）+ `display` 投影（每行按列定义算展示值，数字一律走 `Json.jsNumber` 保 JS 字面量口径）。⚠ **`Json.convert` 吃不下 `toJson()` 直出的节点**（`JsNumberNode` → `VALUE_EMBEDDED_OBJECT`），只吃 `Json.write → Json.read` 之后的 ⇒ 明细行必须**先落盘再读回**（`convertNeedsDiskJson` 钉住这条） |

⚠ **包名坑**：`core/vectorqa/`（本批，向量**质检**）与既有 `core/vector/`（批次 2C-2c，
部署用的向量库注册表 `VectorStores` / `MilvusStore` / `Neo4jNativeVectorStore`）
是**两个完全无关的东西**。两个包的 `package-info` 或首个类的 Javadoc 第一行必须互相点名，
否则日后一定有人把类放错包。

---

## 5. 三个架构决策

### D1 计算子进程：fork JVM（✅ 已拍板）

> **决策见 §0**：生产只用 fork JVM；`InProcessVectorQaWorker` 仅作对拍夹具，`vector-qa.worker.mode` 配置项取消。

**Node 的事实**（`routes/vector-qa.js:480`、`tools/vector-qa/worker.js`）：

- `spawn(process.execPath, [WORKER, taskDir, runId])`，`cwd = ROOT`，
  `stdio: ['ignore','ignore','pipe','ipc']`（stdout 丢弃、stderr 收集前 4096 字符、IPC 报进度）。
- `env: {...process.env, ...CLEARED_KEYS}`：**显式清空 8 个模型 Key**
  （`QWEN_KEY` / `DEEPSEEK_KEY` / `KIMI_KEY` / `GLM_KEY` / `VOLCANO_KEY` /
  `SILICONFLOW_KEY` / `QWEN_EMBEDDING_API_KEY` / `LLM_KEY`）⇒「计算过程不调模型」是
  **结构性保证**，不是约定。
- 进度：worker 每 500ms 或完成时 `process.send({type:'progress',done,total})`。
- 取消：SIGTERM → 等 `KILL_WAIT_MS`(5s) → SIGKILL；删除任务时同一套。
- 父死子亡：`process.on('disconnect', () => process.exit(2))`。
- 终态归属：**worker 自己写 `done`/`failed`**；父进程只在 worker 没写终态时补写
  `cancelled` 或「计算子进程异常退出（信号/退出码）：stderr 最后一行」。

**Java 方案**：`VectorQaWorkerLauncher` SPI，默认 `ForkedJvmVectorQaWorker`。

| 维度 | 做法 |
| --- | --- |
| 进程 | `ProcessBuilder`，可执行文件取 `System.getProperty("java.home") + "/bin/java"` |
| classpath | **自动探测**（§0 OQ-1）：`java.class.path` 是单个 jar ⇒ `-cp <该 jar> -Dloader.main=com.graphbuilder.core.vectorqa.VectorQaWorkerMain org.springframework.boot.loader.launch.PropertiesLauncher`；否则朴素 `-cp <java.class.path> <主类>`。参数恒为 `<taskDir> <runId>`。⚠ **V6 实测偏差 ①**：「是单个 jar」这个判据**不够**——surefire 的 `surefirebooter*.jar` 也是单个 jar，照原方案会在测试环境拼出一条 `PropertiesLauncher` 命令然后 `ClassNotFoundException`；实测判据要**三条同时成立**（只有一个非空条目 + 以 `.jar` 结尾 + **jar 里真有 `org/springframework/boot/loader/launch/PropertiesLauncher.class`**），见 `ForkedJvmVectorQaWorker.springBootFatJar` 与台账 **#265** |
| env | **不继承**：`environment().clear()` 后只放 `PATH` / `JAVA_HOME` / `LANG`，8 个模型 Key 天然缺席（比 Node 的「清空成空串」更干净，但要确认 worker 不读其他 env） |
| 进度 | Java 没有 IPC 通道 ⇒ worker 往 **stdout 写 JSON Lines**（`{"type":"progress","done":n,"total":m}`，同样 500ms 节流），父进程单线程读；stderr 收集前 4096 字符 |
| 取消 | `Process.destroy()`（SIGTERM）→ 等 5s → `destroyForcibly()`（SIGKILL） |
| 父死子亡 | ✅ **已拍板（2026-11-11）**：**worker 侧父 PID 轮询 + 父进程 `addShutdownHook`** 双保险。worker 启动时**一次性**抓住 `ProcessHandle.current().parent()` 的 `pid()` 与 `info().startInstant()`（必须在启动时抓：父死后本进程会被 reparent 到 PID 1，事后再问 `parent()` 拿到的是 init 而不是空），之后每 **1 s** 轮询 `ProcessHandle.of(ppid)`——为空、`!isAlive()`、或 `startInstant()` 变了（PID 被复用）⇒ 立即 `System.exit(2)`（对齐 Node 的 `process.on('disconnect', () => process.exit(2))` 的**退出码 2**）；父进程侧仍保留 `addShutdownHook` → `destroy()`（SIGTERM）→ 等 5 s → `destroyForcibly()`（SIGKILL）。轮询线程是 **daemon**，不挡正常退出；1 s 的孤儿窗口对齐 Node「IPC 断开即退」的量级。⚠ **V6 实测偏差 ②（两处）**：**（a）** 退出用的是 `Runtime.halt(2)` 而**不是** `System.exit(2)`——`System.exit` 会跑 shutdown hook、可能被卡住，而「父死子亡」的全部意义就是**不留孤儿**；**（b）** **父进程侧那半个 `addShutdownHook` 没在 V6 落地，归 V7b**：hook 要知道「哪些运行还活着」，装在 launcher 里就得挂一张静态活表，而那张表正是 V7b `VectorQaJobRegistry` 的职责 ⇒ V6 只交付 **worker 侧轮询**这一重保险（已由宿主机冒烟实测：父死 ⇒ 子退出码 **2**）。✅ **父进程那一重已由批次 V8b 落地**（2026-11-13）：`VectorQaMaintenance.start()` 装 `vector-qa-shutdown` hook、`stop()` 也取消作业，取消动作**复用** `VectorQaJobRegistry.cancelAllInFlight()`（SIGTERM → 等 `kill-wait-millis`（缺省 **5000**）→ SIGKILL，**与 `deleteTaskFully` 同一套序列、只是不删目录**）⇒ **双保险到此两重都在**；⚠ 落点从原计划的 `VectorQaJobRegistry` 挪到 `VectorQaMaintenance`（hook 的**生命周期**跟着 Bean 的 `initMethod` / `destroyMethod` 走最省事，`VectorQaJobRegistry` 只出「取消」这个能力）。⚠ 真机 `kill -TERM` / `kill -9` 验证见 `../V9-host-runbook.md` §5 |
| 终态 | worker 自己写 `done`/`failed`（与 Node 同）；父进程 `finalizeRun` 补写规则逐字照抄 |

**`InProcessVectorQaWorker` 只作对拍夹具**（§7.1 的纪律 3：子进程不进 golden，两侧都直调 worker 主体）。
它**不作为生产可选项交付**，因为有两处无法接受的退化（仍写进 Javadoc，免得日后有人拿它上线）：

1. 「计算不调模型」从**结构性保证**退化成**约定** ⇒ 只能靠「worker 代码路径不注入
   `LlmClient` / `EmbeddingClient`」+ 一条断言测试兜住；
2. 取消退化为协作式（`Thread.interrupt` + `shouldCancel`），**没有 SIGKILL 兜底** ⇒
   死循环的作业杀不掉，`deleting` 会一直挂着。

**取舍**：fork JVM 冷启 **0.3–1s/次**（Node 是 ~50ms），但队列本来就是**串行单并发**
（§5 D3），一次质检动辄几十秒 ⇒ 启动开销可忽略。给 `vector-qa.worker.jvm-args`
配置口（默认 `-Xshare:auto -XX:TieredStopAtLevel=1`）压启动时间。
⚠ **V6 实测偏差 ③**：那个配置口 `graph-builder.vector-qa.worker.jvm-args` **没在 V6 落地**——
`GraphBuilderProperties` 目前**没有 vector-qa 段**，为一个键先开一整段配置类不划算 ⇒
`jvmArgs` 走**构造器缺省**（`DEFAULT_JVM_ARGS` 常量，值与原方案逐字相同），
配置口**延到 V7**（那时 vector-qa 段本来就要为数据目录、TTL、堆上限一起开）。
⚠ 这是一条**遗留**，不是取舍：缺省值虽然相同，但「运维想临时调 `-Xmx` 」目前只能改代码重打包。

### D2 工作簿读取：新 SPI，POI 只当容器

Node 只用 SheetJS 的**三个调用**：

| 调用 | 选项 | 语义 |
| --- | --- | --- |
| `XLSX.read(buffer, {type:'buffer'})` + `sheet_to_json(sheet, {header:1, defval:''})` | `raw` 走默认（**true**） | xlsx：AOA，单元格取**原始值**（数字是 number、布尔是 boolean、日期是序列号），空单元格补 `''` |
| `XLSX.read(text, {type:'string', raw:true})` + `sheet_to_json(..., {header:1, defval:'', raw:false})` | 读入不格式化、**取值时按 SSF 格式化** | csv：AOA，值是**格式化后的字符串** |
| `sheet.SheetNames` / `!ref` | — | 表名与范围决定 AOA 的行列数 |

三个必须逐字对齐的细节：

1. **`defval:''` 只补 `!ref` 范围内**的空单元格，范围外的行列**不补** ⇒ AOA 的行数 =
   范围行数，短行会被补到范围宽度。Java 侧不能简单用 POI 的 `getLastRowNum` 替代
   （POI 的范围与 SheetJS 的 `!ref` 在「末尾空行/空列」上实测有差异）。
2. **表头 = 第 1 行每格 `String(v).trim()`**：数字表头 `1` → `"1"`、布尔 `true` → `"true"`、
   空 → `""`；`summarizeSheets` 再把 `headers.filter(Boolean)`（**丢空列名但保留列位置**）。
3. ~~**csv 的 `raw:false` 会过 SSF**~~ → **✅ V2a/V2b 双双实测：SSF 两条通道都不参与**（台账 **#229**）。
   原文把两个不同调用的 `raw` 当成同一个参数了：
   - `readCsv`：`raw:true` 是给 **`XLSX.read`** 的 ⇒ DSV 解析器在 `finish_cell` 的
     `else if(o.raw)` 处短路（`cell.t='s'; cell.v=s`），**每格都是字符串**；它给
     `sheet_to_json` 传的 `raw:false` 因此**无事可做**（值已经是字符串，格式化不改变任何东西）。
   - `readWorkbook`：两个调用**都不传 `raw`** ⇒ `make_json_row` 的
     `raw = o.raw || !hasOwnProperty(o,"raw")` 求值为 **true** ⇒ 走 `row[hdr[C]] = v`（**原始值**），
     SSF 同样不参与。
   ⇒ `core/text/SheetJsFormat` 在 vector-qa 里**一处都不用**；它只在 2D-2 的 `parse-document`
   渲染面（`sheet_to_csv` / `cell.w`）上有效。

落点：✅ **V2b 已交付**——`server/spi/WorkbookReader`（接口在 server，因为默认实现要 POI）+
`server/adapter/PoiWorkbookReader` + 独立的 `server/config/WorkbookReaderConfiguration`。
前置任务「把 `PoiXlsxTextExtractor.Grid`（`:399`）提成 `SheetJsGrid`」也已完成，且**拆成三个类**
（`SheetJsCell` / `SheetJsRange` / `SheetJsGrid`），两个 extractor 与新 reader 共用一份单元建模；
2D-2 的 docparse golden md5 逐字节未变。

⚠ **V2b 实测补的两条**（原估没有）：

- **首字节分发要在 Java 侧另立一个类**：`readWorkbook` 是 `type:'buffer'` ⇒ `firstbyte` 的
  `case 'buffer'` 返回**原始字节**（不是 `bstrify` 之后的），于是 `0xD0 / 0xFF / 0x89` 三个分支
  **在这条通道上可达**（V2a 的 `readCsv` 上不可达）⇒ 新增 `core/vectorqa/VectorQaBinaryFormats`
  （200 行）复刻 `firstbyte` 的 buffer 支 + `readSync` 的分发 `switch`，并给出
  `isPoiReadable` 判定「这个 label 该不该交 POI」。
- **数字的 JSON 写法要另立一个节点类型**：`readWorkbook` 保留原始类型 ⇒ 数字进 JSON 时必须是
  **JS 的字面量写法**（`1e21` → `1e+21`、`1e-7` → `1e-7`、`-0` → `0`、`0.1+0.2` →
  `0.30000000000000004`）⇒ 新增 `core/json/JsNumberNode`（142 行，`serialize` 用
  `writeRawValue(jsText())`）+ `Json.jsNumber(double)` 工厂 + `Json.numberText` 的对应分支。
  **`DoubleNode` 不可用**（JDK 的 `Double.toString` 在 `1e21` 上给 `1.0E21`，同 #222）。

### D3 进程内作业状态：双单并发队列 + 位置号 + 重启恢复

Node 的口径（全部在进程内存，重启即丢）：

- `embedQueue` / `runQueue` 各**单并发**（`pumpEmbed` / `pumpRuns`：有 active 就不取下一个）。
- `position`：active 返回 **0**，否则 `queue.indexOf(job) + 1`。
- `deleting` Set：删除中的任务**不再写任何状态**（目录即将消失）。
- `isBusy(taskId)`：该任务有任一作业在队列或 active ⇒ prune 跳过它。
- `activityOf(taskId)`：把向量化/测试集/运行三种作业合成一个 `activity` 视图给前端。
- `reconcileTask`：`status==='embedding'` 但没有对应作业 ⇒ 改 `interrupted`
  并写「向量化过程中服务重启了，可以从断点重试」；运行记录同理（**还要回写 run 文件**）。
- `startVectorQaMaintenance`：启动时全量 reconcile + prune 一次，之后 `setInterval(prune, 1h)` 且 `unref()`。

Java 对应：`VectorQaJobRegistry`（**不是 Bean**，由 `VectorQaService` 持有）+
两个 `ArrayDeque` + 单线程 `Executor`；`VectorQaMaintenance` 用自建 daemon scheduler。

⚠ **不能多副本**：作业表、队列、`deleting`、子进程句柄全在进程内 ⇒ 多副本时
`position` / `activity` 互相看不见、取消打不到对方进程的子进程、prune 的 `isBusy`
判断也会漏（见 §10 的「prune 双跑」）。要么单副本，要么把队列外置（**超出本方案范围**，OQ-2）。

---

## 6. 数值与字节级红线

这一段是本批**唯一不可谈判**的部分：向量质检的产物是分数、分位数、名次与分级，
差一个 ULP 就会让「误判/无法区分」翻面，前端报告直接变样。

| # | 红线 | Node 事实 | Java 必须怎么做 |
| --- | --- | --- | --- |
| 1 | 向量文件格式 | `vectors.f32` = Float32 **小端**按行连续存放；`vectors.index.json` = `{dim,count,texts}`；读回时 `buf.length !== count*dim*4` 抛「向量文件长度与索引不一致」 | `ByteBuffer.allocate(...).order(LITTLE_ENDIAN).asFloatBuffer()`；长度校验与错误文案逐字照抄 |
| 2 | 归一化精度 | `data` 是 **Float32Array**，但 `U` 是 **Float64Array**：`n += data[i]*data[i]` 在 double 里累加，`Math.sqrt`，再 `data[i]/n` | 读成 `float[]`，**逐项 widen 到 double 再累加**，`double[] U`；⚠ 不能用 float 累加，也不能换累加顺序（float→double 是精确的 ⇒ 累加序相同即逐位相同） |
| 3 | 范数为 0 | `if (!(n > 0)) throw`（NaN 也走这条），文案「向量范数为 0：<text>」 | `!(n > 0)` 的三值语义要用 `Double.compare` 或直接 `!(n > 0)`（Java 对 NaN 同样为 false）|
| 4 | 余弦夹取 | `s > 1 ? 1 : (s < -1 ? -1 : s)` | 同；⚠ 夹取发生在**每次内积之后**，不是最后统一夹 |
| 5 | 分位数 | `quantile(sorted, q)`：`pos=(n-1)*q`，`lo=floor`，`hi=ceil`，线性插值（numpy 默认口径）；空数组返回 `null` | 逐字移植；`null` 在 JSON 里是 `null` 不是缺席 |
| 6 | 排序 | `Float64Array.from(values).sort()` 是**数值序**（不是 `Array.prototype.sort` 的字典序） | `Arrays.sort(double[])`；⚠ Java 认为 `-0.0 < 0.0`、JS 认为相等，NaN 两侧都排最后 ⇒ **golden 里专门放一例含 `-0.0`** 钉住稳定性 |
| 7 | `round4` | `Math.round(v*10000)/10000`，`null`/`undefined` 原样返回 `null` | Java `Math.round(double)` 返回 **long**（本域数值远小于 2^53，安全）；⚠ `-0.0` 必须序列化成 `0`，走 `JsonValues` 的 JS 数值口径而不是 Jackson 默认 |
| 8 | 大规模降级 | `EXACT_PAIR_LIMIT = 30_000_000`：超过就**不算精确两两对**，改用 `makeFineHistogram()`（`HIST_BIN = 0.02`）近似分位数 | **两条分支都要对拍**；语料造不到 30M ⇒ 用「把阈值临时改成 10」的变异体跑近似分支（并在 golden 里注明阈值来自机械抽取，同 3D-2b 的 `concurrencyExpr` 手法） |
| 9 | 直方图分箱 | `histogramIndex(v)` 与 `nearestCombos(kinds)` 的组合枚举 | 逐字移植；分箱边界（`floor(v / 0.02)`）在负数上的行为要专门测 |
| 10 | CSV 导出 | `toCsv` = `'\uFEFF' + lines.join('\r\n') + '\r\n'`；`csvCell` 的引号/逗号/换行转义 | ✅ **V3b-5 已落地**（`csvCell` 由 V3b-4 先落）：逐字移植；**BOM 与尾随 CRLF 都不能少**（前端直接存 blob）⇒ golden K 段钉「CRLF 数 == 行数 == `rows + 1`」、Java-only 钉「BOM 只在 index **0**」 |
| 11 | 明细列 | `DETAIL_COLUMNS` **十一张表 / 101 列**（⚠ 原写「十张」是把 `BY_ID_COLUMNS` 的 **10 列**混成了表数），每列是 `[key, label, getter?]`，getter 里有 `pct()` / `join('；')` / `map(...).join('；')` 等**中文分号**拼接 | ✅ **V3b-5 已落地**：列顺序、label 文字、getter 逻辑全部照抄（K 段 **30 例**逐列钉：`nearest` 13 / `duplicates` 5 / `loo` 16 / `looById` 13 / `pairs` 15 / `sharedTexts` 5 / `outliers` 13 / `coverage` 8 / `fieldMissing` 4 / `thinTexts` 5 / `placeholderTexts` 4），`evidence.slice(0,3)` 的截断由 `EVIDENCE_EXPORT_LIMIT` + Java-only 断言看守 |
| 12 | 相似度矩阵 | `openMatrixWriter(file, items)` 流式写；**只有「未排除任何 ID 的运行」才生成**，且文件已存在就不重写（`existsSync(matrix) \|\| excluded.size ? null : matrix`） | 生成条件三值逻辑逐字照抄；格式对齐 v0.1 的 `similarity_matrix.py` |
| 13 | JSONL | 每行一个 JSON 对象，`writeJsonl` / `readJsonl` | 键序保留（`ObjectNode`）+ 与 Node 相同的数值序列化 |
| 14 | 原子写 | `writeFileAtomic` = 临时文件 + `renameWithRetry(from,to,5)` | `ATOMIC_MOVE` + `REPLACE_EXISTING`；⚠ 要移植**重试 5 次**这个语义（Node 是为 Windows/并发句柄准备的，Java 侧同样会遇到 `AccessDeniedException`） |
| 15 | ID 与时间 | `newId(prefix)` = `prefix + Date.now() + '-' + randomBytes(3).hex`；`nowIso()` = `new Date().toISOString()` | `System.currentTimeMillis()` + `SecureRandom` 3 字节；ISO-8601 毫秒 + `Z`（用既有 `Clock` 接缝，对拍注入固定时钟） |
| 16 | 路径穿越防护 | `TASK_ID_RE = /^vq-\d{13}-[0-9a-f]{6}$/`、`SUB_ID_RE = /^(ts-)?\d{13}-[0-9a-f]{6}$/` | 逐字移植（含「runId 无 `ts-` 前缀但共用 `SUB_ID_RE`」这个细节）；非法 ID 抛「非法任务 ID」 |
| 17 | 数字查询参数 | `intParam(v,dflt,lo,hi)`：`null`/`undefined`/`''` → 缺省（因为 `Number(null)===0`），`Number.isInteger(n) && lo<=n<=hi` 才取值 | 复用 `JsNumbers`；⚠ `pageSize` 上限 500、`page` 上限 1e9，超界回落**缺省值**而不是夹取 |
| 18 | 参数归一 | `normalizeRunParams` 的 `intIn` / `numIn`（`numIn` 对 `null`/`''`/boolean 直接 NaN）+ `pick`（**按 config.fields 顺序过滤**，不是按入参顺序） | `pick` 的顺序语义是关键：返回的数组顺序恒等于配置里的字段顺序 |
| 19 | 上传校验 | `.xlsx` 必须以 `50 4B 03 04` 开头，否则「不是有效的 xlsx 文件」；扩展名白名单外 → 「只接受 .xlsx 文件」；`fileName` 取 `path.basename` 后截 200 字符 | 魔数校验**在解析之前**；`basename` 的语义要覆盖 `\` 与 `/` 两种分隔符（Node 的 `path.basename` 在 POSIX 下只认 `/`） |
| 20 | 空表判定 | `if (!sheets.some(s => s.headers.length))` → 「文件中没有带表头的工作表（表头须在第 1 行）」 | `headers` 是 `filter(Boolean)` **之后**的数组 |

**二十条红线的落地进度（V3b-4 之后；⚠ V3b-4 的 `runChecks` 一族**关闭了第 8 条**、并落地了第 **12** 条的**写盘格式那一半**（BOM 一次 / CRLF / 前两行各两个前导逗号 / `toFixed(6)` / `.tmp`→改名），只剩第 12 条的**生成条件三值逻辑**（`existsSync(matrix) \|\| excluded.size ? null : matrix`，在 `routes/vector-qa.js` 的 run handler 里）属 **V7**；⚠ V3b-3 的 `buildPairs` 一族**不新增红线**，但给三条各加了一处钉子——第 **5** 条（`Float64Array.sort` vs `Arrays.sort`）由新提成的公共 API `VectorQaMaths.sortValues` 承接、`correctMargins` 的分位数走它；第 **6** 条（`round4`）由 `buildPairsLowMarginMaxIsRound4` 钉住「`summary.lowMarginMax` 过 `round4`、`wrongRatePct` / `lowMarginPct` **原样回显 params**」；第 **18** 条（参数归一）由 H 段 47 例 `buildPairs` 的 `args` 只出现**原始** `config` 与 `raw` **顺带**再钉一次（`pairWrongRatePct` 缺省 50 / `pairLowMarginPct` 缺省 5、区间 `[0, 50]`）：
- ✅ **已钉死（对拍 + 反向验证双重证据）**：**1 / 2 / 3 / 4 / 5 / 6 / 7 / 8 / 9**（第 1 条 V1a、
  第 2–5 / 7 / 9 条 V3a，**第 8 条 V3b-4**，**第 6 条的 NaN 次序与第 9 条的 `nearestCombos` 枚举由 V3b-1 补齐**：
  `rankIdsAggregateKZero` 钉「`Array.prototype.sort` 把 NaN 比较结果当 `+0` 且稳定 ⇒
  全 NaN 时保持插入序」、`judgeNaNScoreIsWrong` / `judgeVoteModeNaNScoreFallsToMax` 钉
  「NaN 两个比较都假 ⇒ 落误判 / 落到 `max` 之差」，变异 C13（比较器换 `Double.compare`）
  与 C14（`\|\|` 写成 `!= 0`）都 RED；`nearestCombos` 的六例 + 变异 C04 / C05 / C06 / C31 全 RED）。第 2 条的「float→double 逐项 widen 再累加」在
  `VectorQaDataset` 里显式写成 `double v = row[k]`（不是 `float` 累加）；
  第 3 条用 `!(n > 0)` 保住 NaN 的三值语义；第 7 条另加一条 V3a 新发现：
  「先除后舍」与「先乘后舍」在 `|v| ≥ 1e11` 上**分叉**（#234），F 段的 `round4Table`
  已补一行 `-6389043493914.1875` 钉住。
  **第 8 条的近似分支本体在 V3b-4 真跑过**：30M 的阈值造不出真语料 ⇒ 生成器把 `checks.js`
  **再复制一份**、只把 `const EXACT_PAIR_LIMIT = 30_000_000;` 换成 **3** 后 require 副本
  （`checksWithLimit(limit)`，写盘前先 `includes` 断言、替换没命中就红），Java 侧走
  `runChecks` 的**五参重载**（`exactPairLimit`）⇒ `method` 从 `exact` 翻成 `histogram-1e-4`、
  多出 `approximate: true`、`inter` 的七位分位数改由 `makeFineHistogram` 反查，
  两条分支**都有 golden**；变异 R35（两个字面量互换）/ R36（`from` 写成 0）/
  R34（inter 的分布不排序就取分位）全 RED ⇒ **§12 的 R3 翻 ✅**。
- 🟡 **部分钉住**：只剩 **12** 一条（**写盘格式那一半已由 V3b-4 落地**：G 段的
  `openMatrixWriter` 6 例 + `runChecksMatrixWiring` 逐字节看守 BOM / CRLF / 表头两个前导逗号 /
  `toFixed(6)` / `.tmp`→改名 / `abort` 删 tmp；剩下的**生成条件三值逻辑**在
  `routes/vector-qa.js` 的 run handler 里 ⇒ 属 **V7**）。
  ⚠ 第 6 条与第 9 条在 V3b-1 之后**转 ✅**（判据见上一条）；`-0.0` 那一半在 V3a 就已钉
  （入参侧 `jsnum` 记 `"-0"`、出参侧 `outnum` 折 `"0"`），V3b-1 另加 `@-0` **哨兵**
  把「入参侧的 `-0`」也钉住了（`numIn` 会**原样返回 `-0`**，台账 **#238**）。
- ✅ **已由 V1a 落地（存储面）**：**13 / 14 / 15 / 16**——JSONL 键序、`renameWithRetry` 的
  5 次重试、`newId` 的 `<prefix><millis>-<6hex>`、两个防穿越正则，均在 golden A 段 89 例里。
- ✅ **V3b-1 另落地 1 条**：**18 参数归一**——`intIn` / `numIn` / `pick` 三者的**相反口径**
  （`intIn` 不特判空值 ⇒ `Number(null)` 与 `Number('')` 都是 **0** 会真的参与范围判断，
  `numIn` 先把 `null` / `''` / boolean 折成 NaN）、越界**回落默认值而不是夹取**、
  `pick` 的**配置 → 入参**过滤方向（⇒ 产物顺序恒为字段序）都由 G0-② 的 **56 例** +
  变异 R01–R28 钉住；五条错误文案的**顺序与互斥关系**也在里面（R18–R23）。
- ✅ **V3b-5 落地 2 条**：**10 / 11**（`VectorQaCsvExport`：`toCsv` 的 BOM+CRLF 拼装
  与 `DETAIL_COLUMNS` **十一张**列定义表 / **101 列**；⚠ `csvCell` 那一小块**已由 V3b-4 落地**并与矩阵写盘共用）
  ⇒ 20 条红线到此**只剩第 12 条的生成条件三值逻辑**（属 V7）没落地。
- ⚠ **V4 不新增也不关闭任何红线**：`evaluate.js` 复用 V3b-5 已钉住的 `BY_ID_COLUMNS`
  （**同一批 `Column` 实例**）与 `toCsv`（`detailCsv` 只是委托），J 段 **53 例**另给第 **5** 条
  （`Float64Array.sort` vs `Arrays.sort` 的 `-0.0` / NaN）钉了一处旁证——`rejectionSweep` 的
  得分列表被 `filter((s) => s !== null)` 清空时**早退成空表**（⚠ 这一支 golden 造不出：
  `top1Score` 只可能是数字或 `null`，而 `NaN` 要靠「查询向量与全部候选都正交且夹取后仍为 NaN」
  才出现 ⇒ 由 Java-only 断言直接喂 `NaN` 钉住）。
- ⬜ **未开工**：**17 / 19 / 20**（V7 的路由参数面与上传校验面；其中 19 的魔数校验 V2b 已在
  `VectorQaBinaryFormats.isPoiReadable` 备好零件，但**路由层的那道校验还没写**）。
- ✅ **第 12 条的生成条件三值逻辑已由 V6 落地**（`worker.js:59` 的
  `existsSync(matrixFile) \|\| excluded.size ? null : matrixFile` ⇒ **M5 那 3 例**专钉：
  首次 + 未排除 ⇒ 生成、重跑 ⇒ 不生成、有排除 ⇒ 不生成，见 `03-parity-testing.md` §3.38）
  ⇒ ⚠ **§6 的 20 条红线到此全部关闭**（V6 关闭第 12 条、且不新增红线）。

---

## 7. 对拍与验收

沿用工程既有口径：**Node golden 对拍 → Java 解释器 → 反向验证 → `mvn -B test` 全量 → 文档同步**。

### 7.1 语料

新增 `parity/dump-vectorqa.js`（预计 **2000–2800 行**；~~**A + D + C + F + G0 + I + H + G + K
九段已交付，当前 5118 行**~~ ⇒ ⚠ **V7 之后实测 10374 行、A–M 二十二个分组全部交付**，
早已超出原估区间上沿，逐批增量见 §8.1）→ **三份产物**：core 的 `vectorqa-golden.json`
（**二十二段 / 923 例**）+ server 的 `vectorqa-workbook-golden.json`（**B 段 40 例**）
+ server 的 `vectorqa-routes-golden.json`（**L 段 182 例**，**V7 新增**），十四段
（⚠ 生成器实测已排到 **二十二个 `caseCounts` 分组**：C 段拆成 `csv` + `workbook`、
G0 段是三个顶层键、B 段与 L 段各自单独成一份文件）：

| 段 | 面 | 预计例数 |
| --- | --- | --- |
| A | store：ID 正则、TTL、目录布局、克隆、原子写、列表排序 | ~~30~~ → **89（✅ V1a 实测**：`ids` 31 / `paths` 4 / `task` 22 / `ttl` 13 / `vectors` 7 / `jsonl` 7 / `atomic` 5；golden 21202 字节，md5 `d4ac4377df6c7f7ed9c7a9ede8a30554`（V1a 实跑值；文档原写 `7bc22c1d…` 属抄错，见台账 #223），复算方式见 `03-parity-testing.md` §3.26**）** |
| B | workbook：xlsx → AOA（数字/日期/布尔/公式/空单元格/多表/范围裁剪/表头 trim） | ~~35~~ → **40（✅ V2b 实测**：B1 8 / B2 18 / B3 10 / B4 4；`vectorqa-workbook-golden.json` **28940 字节**，md5 `ae45e633a364d398a2b2147e53cbb594`，**16** 条机械抽取串；**core 那份 golden 的 311 例逐字节未变**已用 `cmp` 实证。⚠ **B 段必须落 server 模块**：POI 只在 server，而 `VectorQaGolden` 在 core、不能被 server 复用 ⇒ 生成器加 `--server-out`，server 侧另有一份 `VectorQaWorkbookGolden` 夹具。⚠ 与 C 段的关键差别是 xlsx 通道**两个调用都不传 `raw`** ⇒ `make_json_row` 的 `raw` 求值为 true ⇒ 数字/布尔**保留原类型**、日期是序列号、**SSF 整段不参与**（原估写的「`raw:false` 时才走 SSF」是错的，见台账 **#229**），复算方式见 `03-parity-testing.md` §3.29**）** |
| C | workbook：csv → AOA（BOM、引号、分隔符嗅探、首字节格式分发）+ `summarizeSheets` / `getSheet` | ~~25~~ → **109（✅ V2a 实测**：`csv` 87 / `workbook` 22；golden 累计 **311 例 / 154972 字节**，md5 `4e2208fdcecf03b75dfca3f631dbd67f`，**A 段 89 + D 段 113 例逐字未变**已用子对象比对实证，复算方式见 `03-parity-testing.md` §3.28**。⚠ 原估的两个前提都错了**：① `readCsv` 走的是 **`raw:true`**，`finish_cell` 在 `else if(o.raw)` 处短路 ⇒ **SSF 完全不参与**（数字/日期/`TRUE`/`=公式` 一律字符串），原估「`raw:false` 的 SSF 格式化」是 xlsx 通道的事；② 语义**不在 `workbook.js` 里**（后者只 3 行），而在 `node_modules/xlsx/xlsx.js` 的四处 ⇒ 例数从 25 涨到 109**）** |
| D | texts：默认配置识别、意图列、`normalizeConfig`、两套 validate、`extractTexts`、preview、warnings | ~~45~~ → **113（✅ V1b 实测**：`config` 68 / `texts` 45；golden 累计 **202 例 / 125365 字节**，md5 `3cd6046b225c2ba4be45d7b898238f6e`（**V1b 交付当时**；V2a 之后累计 311 例 / 154972 字节，md5 `4e2208fd…`），**A 段 89 例逐字未变**已用子对象比对实证，复算方式见 `03-parity-testing.md` §3.27**）** |
| **E** | **分段向量化（✅ V5 已交付）**：`embedAll`（分段 100/段、断点续跑、维度守卫、缓存一致性抽检、`meta` 十键）+ `embedQueries`（**不写盘**、`meta` 四键）+ `segmentHash` / `segFile` / `EMBED_SEGMENT_SIZE` / `VectorQaError` 的形状 | ~~30~~ → **79（✅ V5 实测**：E0 导出面与常量 **5** / E2 `embedAll` 正常路径 **8** / E3 断点续跑 **18**（**1** 命中 + **13** 种不命中 + 段基址 + 统计聚合 + 老文件兼容 + 连跑两趟）/ E4 错误与取消 **17** / E5 缓存一致性抽检 **14** / E6 `embedQueries` **17**。⚠ **交付时是 73**（E3 13 / E5 13），反向验证第一轮的 **17** 条存活变异里有 **6 条是语料缺口** ⇒ 补 **6 例**（E3 **+5**：`…MissOnHashCase` / `…MissOnModelTypeCoercion` / `…MissOnVectorsLonger` / `…MissOnVectorsObjectSameSize` / `…HitRowsCarrySegmentBase`；E5 **+1**：`embedConsistencyRoundedIntegralInMessage`；**只加不改**——既有 73 例与 `HASH_INPUTS` / 断点种子语料一字未动）；golden 累计 **871 例 / 1426195 字节**，md5 `3c4afdadaf853f9e38829234affd3d38`，**既有 792 例逐字未变**已用子对象比对实证（既有顶层键里**只有 `caseCounts` 变了**、新增顶层键 = **28 个 `embed*Source`** + `embed`），**server 那份 40 例 `cmp` 逐字节相同**（md5 仍 `ae45e633…`）、**双跑 `cmp` 逐字节相同**；机械抽取串 **81 → 109** 条（core），全工程 **97 → 125** 条。⚠ 原估 30 例偏低近三倍，原因有三：① `embedAll` 的**断点续跑判据是五项连乘**（`saved` 存在 + `hash` 相同 + `model` 相同 + `vectors` 是数组 + 长度相同）⇒ 每一项都要一条「单独不命中」的用例，光 E3 就 **18** 例；② **错误与取消是三条独立路径**（`EMBEDDING_DISABLED` 在入口、`EMBEDDING_CANCELLED` 有三个可取消点、`EMBEDDING_FAILED` 有五种取回形状）⇒ E4 **17** 例；③ `embedQueries` 与 `embedAll` **共用分段但不共用守卫**（前者的维度守卫有 `model` 为空 / `expectedDim` 为 `0` / `undefined` / `null` 四个跳过分支）⇒ E6 **17** 例。⚠ **语料注入靠 `VectorQaEmbeddingPort`**：E 段每例的 `args` 带一份假服务脚本（`{threw,value}` / `{threw,error}` 两种 attempt）+ 逐字节的断点文件种子 `seed[{name,raw}]` + 取消计数器 `cancelAt` / `cancelTruthy` ⇒ 测试类**只读 golden 重建现场**，一条期望值都不写死。⚠ **`segmentHash` 的两个空值口径拍不进语料**（Node 侧真传 `null` 进 `model` / `texts`，产物会带 `undefined` ⇒ 直接撞生成器纪律 **13** 的 `assertNoUndefined`）⇒ 改由 **2 条 Java-only 断言**钉住，Java-only 累计 **106 → 108**） |
| F | 数值核：`buildDataset` / 余弦 / `quantile` / `describe*` / 直方图 / `round4` / `-0.0` / NaN | ~~40~~ → **55（✅ V3a 实测**：F1 `buildDataset` 13 / F2 余弦 8（`cosineToRows` 5 + `cosineOfRows` 3）/ F3 `normalizeVector` 5 / F4 `quantile` 7 / F5 `describe*` 9 / F6 `makeFineHistogram` 8 / F7 `histogramIndex` 1 / F8 `round4` 2 / F9 常量面 2；golden 累计 **366 例 / 186004 字节**，md5 `b7c384daf74fcb0955aa2c55e781773d`，**A/C/D 三段 311 例逐字未变**已用子对象比对实证（新旧 golden 唯一变化的顶层键是 `maths`），**server 那份 40 例 `cmp` 逐字节相同**；机械抽取串 **19 → 32** 条。⚠ 三条编码口径：**入参走 `jsnum`**（`Object.is(v,-0)?'-0':String(v)`，能区分 `-0`）、**出参走 `outnum`**（普通 `String(v)`，`-0` 折成 `"0"`）、**向量行走 `f32row`**（先建真 `Float32Array` 再记下 float32 精确字面量 ⇒ Java 侧 `(float) Double.parseDouble(s)`）。⚠ **`describeToJson` 把八个键全记成字符串，含 `count`**（`"0"` / `"3"`）。⚠ JS 的整数样对象键会被提前并按数值升序 ⇒ `quantile` / `histogramIndex` / `round4` 三张表**必须记成 `[输入, 输出]` 数组**（台账 **#236**，新立**生成器纪律 12**），复算方式见 `03-parity-testing.md` §3.30**）** |
| **G0** | **前置纯函数（✅ V3b-1 已交付）**：等价 ID 四件套 / 运行参数归一 / 排序与判定 | ~~—~~ → **159（✅ V3b-1 实测**：`equivalence` **55** = `equivalenceIndex` 14 / `groupOf` 5 / `parseEquivalenceText` 24 / `suggestEquivalenceByName` 12；`runparams` **56** = `splittableColumns` 5 / `normalizeRunParams` 51；`ranking` **48** = 常量面 2 / `nearestCombos` 6 / `rankIds` 15 / `judge` 16 / `topList` 9；golden 累计 **525 例 / 322168 字节**，md5 `14dda6ef7c686920f232a1fe731225bc`，**既有 523 例逐字未变**已用子对象比对实证（唯一变化的顶层键是 `runparams` / `ranking` / `caseCounts`）、**server 那份 40 例 `cmp` 逐字节相同**；机械抽取串 **32 → 45** 条（core），全工程合计 **61** 条。⚠ **段名不占 G**（G 留给 `runChecks`）：生成器里叫 `G0-①/②/③`，golden 里是**三个独立顶层段**，三段各由一个测试类独占 ⇒ 覆盖守卫只要 `assertSectionSize` + `assertSectionCovered`。⚠ **五条编码口径**：`@undefined` 哨兵（`type` 与 `config.fields` 的缺省值**是 `undefined` 不是 `null`**）、`@-0` 哨兵（**入参侧也会丢符号位**，台账 #238，且哨兵可能嵌在里层 ⇒ `revive` 必须**递归**，#241）、全部 double 走 `jsnum`、`paramKeys` **显式记 15 个键的顺序**、`rankIds` 的产物是四键对象 `{id, score, max, maxJ}`。⚠ 其中 **7 条是 `throws` 用例**（`equivalence` 2 / `runparams` 4 / `ranking` 1）；新增的 **2 例**是反向验证逼出来的语料缺口（#242 顿号连接符、#243 `judge` 的组内过滤），复算方式见 `03-parity-testing.md` §3.31**）** |
| **G** | **库内质检主体（✅ V3b-4 已交付）**：`runChecks` 的十项明细 + `summary` 八键 + `details` 十一张表 + `openMatrixWriter` + `SEVERITIES` / `SEVERITY_LABELS` | ~~40~~ → **32（✅ V3b-4 实测**：常量面 **1** / `openMatrixWriter` **6** / 全量产物 **5** / `pick` 投影 **17** / `keys` 投影 **1** / 自定义投影 **2**；golden 累计 **709 例 / 855123 字节**，md5 `029ce51d5ede617a50ed8a6904065a14`（首跑 **704 例**、md5 `2636abff…`，补完反向验证的夹具缺口后 **+5 例**；**既有 704 例逐字未变**已用子对象比对实证 `changed 0 / added 5`、67 个机械抽取串一个未变、**server 那份 40 例 `cmp` 逐字节相同**）。⚠ 原估的「一组 300×384 的真实规模」**没做也不需要**：近似分支改由「把 `EXACT_PAIR_LIMIT` 换成 **3** 的 `checks.js` 副本」真跑（`checksWithLimit`），比造大语料**便宜四个数量级**且确定性可复算。⚠ 四条口径与前几段不同：**产物一律不编码**（同 H 段）/ **入参是三件套**（数据集 + `config` + `raw`）/ **只记投影、不重复记全量**（解析器两侧各写一份：生成器的 `resolve` 与 Java 的 `JsonPaths.resolve`，每例**只能有 `pick` 与 `keys` 之一**）/ **近似分支第一次真跑**。⚠ **没有 `throws` 用例**；反向验证逼出的 **5 例夹具补强**（C2 / C3×2 / C4 / C5）也在这一段，见 **#253**） |
| **H** | **易混淆 ID 对与判定汇总（✅ V3b-3 已交付）**：`buildPairs` 的三级分层 / 证据 / `sharedRows` / 冲突列 + `summarizeJudged` / `byIdAccuracy` / `idTierOf` / `idTierLabel` / `idHealth` / `wrongByRank` 六个汇总函数 + 九组常量 | ~~30~~ → **95（✅ V3b-3 实测**：constants **4** / `summarizeJudged` **8** / `wrongByRank` **4** / `byIdAccuracy` **11** / `idTierOf` **3** / `idTierLabel` **3** / `idHealth` **13** / `buildPairs` **49**（含 **2 条 throws**）；golden 累计 **677 例 / 654185 字节**，md5 `dbc81c54d620ea9c70ea0a9d5e3b4379`，**既有 582 例逐字未变**已用子对象比对实证（既有顶层键里**只有 `caseCounts` 变了**，新增顶层键 = **16 个 `*Source`** + `pairs`），**server 那份 40 例 `cmp` 逐字节相同**。⚠ 例数比原估多 **65**：其中 **9 例是反向验证补的**（P08 / P20 / P26 / P32 / P40 / P45 / P46 / P51 / H05 第一轮跑绿 ⇒ 逐条补语料后转红），另 **2 例**是台账 **#249** 的 throws 用例**）** |
| **I** | **文本体检（✅ V3b-2 已交付）**：`textChecks` 的字段缺失 / 薄弱文本 / XX 占位符 / 条数分布 | ~~20~~ → **57（✅ V3b-2 实测**：fieldMissing **12** / thin **23** / placeholder **11** / histogram **8** / shape **3**；golden 累计 **582 例 / 468743 字节**，md5 `6580f4fba0b1d5ea3e1fc21411671cb8`，**既有 525 例逐字未变**已用子对象比对实证（既有顶层键里**只有 `caseCounts` 变了**，新增的三个顶层键是 `textchecks` / `placeholderReSource` / `textChecksSource`），**server 那份 40 例 `cmp` 逐字节相同**；机械抽取串 **45 → 47** 条。⚠ 原估 20 例偏低近三倍，原因有三：① `textChecks` 产**四张表 + 一个两层直方图**，五组键序都是产物；② `summary.fieldMissing` 与 `summary.textCountByKind` 的键来自**用户数据**（列名 / kind）⇒ JS 的 own-property 序第一次成为契约，需要专门用例（整数样列名 `0` / `9` / `10` / `2024`、整数样 kind `"0"`）；③ **没有 `throws` 用例**——`records == null` 的 NPE 只能由 Java-only 断言钉（Node 侧是 `TypeError`、消息文本不跨语言）。⚠ 反向验证逼出**三处语料修正 + 一处生成器缺陷**（台账 **#245–#248**，新立**生成器纪律 13**：编码后的产物必须递归断言「没有 `undefined`」，因为 `JSON.stringify` 会**静默丢键**），复算方式见 `03-parity-testing.md` §3.32**）** |
| **J** | **库外评测（✅ V4 已交付）**：`parseTestset`（`expected_ids` 的 `；`/`;` 切分、未知 ID 告警与 20 条截断、空 query 跳过）、`runEvaluate`（正负样本分派、等价组、被排除 ID、三种聚合、进度序列、键序）、`rejectionSweep`（阈值扫描与 F1）、evaluate 自己那份 `DETAIL_COLUMNS` 与三张明细表的 CSV 导出 | ~~30~~ → **44** → **53（✅ V4 实测**：表面与常量 **5** / `parseTestset` **18** / `runEvaluate` **17** / `rejectionSweep` **9** / CSV 导出与列定义 **4**，含 **2 条 throws**（维度不符 / 查询向量缺失）。⚠ **交付时是 44**（5 / 13 / 14 / 8 / 4），反向验证又补 **9 例**（J1 **+5** / J2 **+3** / J3 **+1**，**只加不改**：既有 44 例与综合语料 C1 / EV1 / EV2 一字未动）；golden 累计 **792 例 / 1217853 字节**，md5 `ec05d1daf841560548a3f14ce78b83ad`，**既有 739 例逐字未变**已用子对象比对实证（既有顶层键里**只有 `caseCounts` 变了**、新增顶层键 = **7 个 `*Source`** + `evaluate`、**19 个既有段的用例对象一个没动**；补 9 例时又比了一次：791 → 792，既有 52 个 `evaluate` 用例**一个没动**），复算方式见 `03-parity-testing.md` §3.36**）** |
| **K** | **CSV 导出面（✅ V3b-5 已交付）**：`BY_ID_COLUMNS` / `DETAIL_COLUMNS` 两张列定义表 + `pct` / `directionText` / `conflictText` / `evidenceText` 四个文案函数 + `toCsv` + **十一张**明细表的逐表导出 | ~~20~~ → **30（✅ V3b-5 实测**：列定义面 **5**（`BY_ID_COLUMNS` 10 列 / 11 张表的表序与逐表列数 / **101 列**的 `[key, label, 有无 getter]` 三元组逐列 / `looById` 的展开 / `module.exports` 的导出面）/ `pct` **1** / `directionText` **2** / `conflictText` **2** / `evidenceText` **2** / `toCsv` **3** / **十一张明细表 15**（11 张各 1 例 + `coverage` 的 `below_min` 文案 + `pairs` 的两组冲突 + `sharedTexts` 的三 ID 共用 + `placeholderTexts` 的命中行）；逐表列数 **101** = `nearest` 13 / `duplicates` 5 / `loo` 16 / `looById` 13 / `pairs` 15 / `sharedTexts` 5 / `outliers` 13 / `coverage` 8 / `fieldMissing` 4 / `thinTexts` 5 / `placeholderTexts` 4；golden 累计 **739 例 / 950116 字节**，md5 `41c71c3d0793e9a458e24a5b4c9fac50`，**既有 709 例逐字未变**已用子对象比对实证（既有顶层键里**只有 `caseCounts` 变了**，新增顶层键 = **7 个 `*Source`** + `csvexport`），**server 那份 40 例 `cmp` 逐字节相同**；机械抽取串 **67 → 74** 条（全工程 **83 → 90**）。⚠ 原估 20 例偏低：① 101 列的**列序与中文表头**全是契约，必须**逐列**钉（一例 3 元组 ×101）；② 十一张表**各要一例**真实产物，且语料一律喂 `runChecks` 的 `details.*`（不手拼行对象，否则 getter 的入参形状与生产路径分叉）；③ 反向验证逼出**新语料 C6**（三列配置 `RC_CONFIG2`）一次补三处夹具缺口——`conflictText` 的**长度 ≥2** 支、`sharedTexts` 的**非空**支（`SHARED_TEXT_MIN_IDS=3` 要三个 ID 共用）、`placeholderTexts` 的**命中**支，⚠ **只加不改**：综合语料 C1 一行未动。⚠ 值编码用 `[类型标签, 字面量]` **二元组**（`valueSpec` / `reviveValue`），因为 `undefined` / `null` / `''` / `0` / `'0'` / `-0` / `NaN` 在 CSV 路径上会**撞车**，见 `03-parity-testing.md` §3.35**）** |
| **L** | **routes：19 端点 × 成功/错误/边界（✅ V7 已交付）**：响应头逐字节、成功与错误两种外壳、404、OPTIONS 204、413、坏 JSON | ~~90~~ → **182（✅ V7 实测**：**新文件** `graph-builder-server/src/test/resources/parity/vectorqa-routes-golden.json` **471825 字节**、md5 `b70b488032ccd063d1d799c7241624e6`，`routes` **一个顶层段**装完 182 例；状态码分布 **200×108 / 400×27 / 404×22 / 409×17 / 413×2 / 204×2 / 500×2 / `handled=false`×2**，`bodyKind` **json 173 / csv 5 / empty 2 / none 2**，方法分布 **GET×106 / POST×45 / PUT×25 / DELETE×4 / OPTIONS×2**；**93** 条机械抽取串进 `routeSources`） |
| **M** | 状态机：队列位置、取消、删除中、prune、interrupted 恢复、worker 终态归属 | ~~35~~ → **拆成两半交付、没有独立的 M 段**：**worker 终态归属**那一半是 **V6** 落在 core golden 的 `worker` 段 **52 例**；**队列位置 / 取消 / 删除中 / prune / interrupted 恢复**那一半**并进了 L 段**（`createRunSecondQueuesWhileFirstRuns` / `cancelRunningRunSendsSigtermAndWritesCancelled` / `cancelQueuedRunWritesCancelledFileAtOnce` / `deleteTaskEscalatesToSigkillWhenSigtermIgnored` / `tasksPrunesExpiredTaskOnRead` / `maintenanceReconcilesInterruptedTasksOnStart` 等），因为它们在 Node 侧**只有 HTTP 一面可观测** |
| **合计** | — | ~~≈ 470~~ → ~~≈ 655~~ → ~~≈ 670~~ → ~~≈ 829~~ → ~~≈ 866~~ → ~~≈ 932~~ → ~~≈ 964~~ → **≈ 1036**（**已实测 1145 = 全部十四段交付完毕**：A 89 + B **40** + C **109** + D 113 + F **55** + G0 **159** + **I 57** + **H 95** + **G 32** + **K 30** + **J 53** + **E 79** + **M（`worker`）52** + **L（`routes`）182**，三份 golden 分别是 core **923 例 / 1743187 字节**、server workbook **40 例 / 28940 字节**、server routes **182 例 / 471825 字节**；C 段实测比原估多 84 例、F 段多 15 例、B 段多 5 例、**I 段多 37 例**、**H 段多 65 例**、**K 段多 10 例**、**E 段多 49 例**、G 段少 8 例、**G0 段的 159 例原估里压根没有**——等价 ID / 运行参数 / 排序判定原先被算在 G、H 两段里）。⚠ **B 段与 L 段各自落在一份单独的 golden 文件里**（都在 server 模块），所以「全表例数」现在是 **923（core）+ 40（server workbook）+ 182（server routes）= 1145 例** |

**V2b 侦察结论（V2a 交付那一轮顺手用真 Node + SheetJS 0.18.5 实测，`/tmp/probe-wb.js` 与
`/tmp/probe-wb2.js`）**。⚠ 这些曾是**待验证的推断**；**V2b 已交付**，下面逐条标注实测结果
（✅ 确认 / ⚠ 结论对但**理由**错 / ❌ **证伪**）。10 条里 **7 条确认、2 条理由错、1 条证伪**：

1. **`sheet_to_json` 的 `raw` 默认是 `true`**（`readWorkbook` 没传这个参数）⇒
   `readWorkbook` **保留原始类型**：数字是 JSON 数字、布尔是 JSON 布尔、日期是**序列号**
   （`45306.33383101852`，因为路由没开 `cellDates`）、缺失格是 `defval` 的 `''`。
   ⚠ 这与 `readCsv` **正好相反**：`readCsv` 的 `raw:true` 是给 **`XLSX.read`** 的
   （让 DSV 解析器把每格存成 `t:'s'`），而它给 `sheet_to_json` 传的是 **`raw:false`**——
   只是因为格子已经是字符串，格式化不改变任何东西。**「xlsx 走 SSF、csv 不走」这句话是反的**。
   ✅ **确认**（B 段 18 例夹具实测），并登记为台账 **#229**：`raw` 在两条通道里指的是
   **不同调用的不同参数**——`readCsv` 的 `raw:true` 给 `XLSX.read`，`readWorkbook` 一个都不传；
   后者靠 `make_json_row` 的 `raw = o.raw || !hasOwnProperty(o,"raw")` 求值为 **true** 落到原始值。
   ⚠ 推论（本条没写出来的那半句）：**`core/text/SheetJsFormat` 在 vector-qa 里一处都不用**（§4.1 已订正）。
2. **表头是 `String(v).trim()`，作用在 raw 值上** ⇒ 数字表头 `1` → `"1"`、`2.5` → `"2.5"`、
   `true` → `"true"`、日期序列号 → `"45306.33383101852"`、`null` → `""`、`'  pad  '` → `"pad"`。
   ⚠ 必须用 `JsNumbers.toString`（#222：`JsonValues.jsString` 在 `>=1e21` 上给 `"1.0E21"`）。
   数据行**不 trim**（`" nbsp "`（U+00A0）与 `"line\nbreak"` 原样保留）。
   ⚠ **结论对、`null → ""` 的理由错**：不是 `String(null)` 给出 `""`（那会给 `"null"`），
   而是 `aoa_to_sheet` **压根不为 `null` 造格子** ⇒ 走的是 `make_json_row` 的
   **缺格支**（`if(defval===undefined) continue; if(hdr[C]!=null) row[hdr[C]]=defval;`）⇒ 得 `defval` 的 `''`。
   真正给出字符串 `"null"` 的是**错误格** `#NULL!`：`case 'e': v = (v==0 ? null : void 0)` ⇒
   错误码 0（`#NULL!`）变成 JSON `null`，再被表头那侧的 `String(v).trim()` 写成 `"null"`
   （`readWorkbookErrorCodeCells` / `readWorkbookHeaderRawValuesStringified` 两例分别钉住）。
3. **`!ref` 决定一切**：`!ref` 指到没有格子的区域（`C4:D5`）⇒ 整表全是 `''`；
   没有 `!ref` 的空表 ⇒ `{name, headers:[], rows:[]}`；行比表头短 ⇒ `defval:''` 补齐
   （`[3]` → `[3,""]`）。⇒ **`SheetJsGrid` 的 `Range.resolve` 已经是这套语义**（2D-2 建好的）。
   ✅ **确认**，但 V2b 在这条上挖出一个**原估完全没有的坑**（台账 **#232**）：
   `!ref` 的来源有两条（`<dimension ref="…"/>` 与 refguess），而 `<dimension>` 那条要求
   **① 正则 `dimregex = /"(\w*:\w*)"/` 必须匹到冒号** ② 只在 `data1.slice(ridx, ridx+50)`
   的 **50 字符窗口**里找 ③ 找到后还要过 `parse_ws_xml_dim` 的有效性检查
   （`d.s.r<=d.e.r && d.s.c<=d.e.c && d.s.r>=0 && d.s.c>=0`）⇒ **单元格 dimension
   `<dimension ref="A1"/>` 不被 SheetJS 采纳**，会回落到 refguess。
   ⚠ 这条坑在 2D-2 那批被**出口掩盖**了：`sheetEntry` 会把表头行切掉再滤空表头，
   于是「1×1 全空」与「零行」产物相同、`toCsv` 两边都给 `""` ⇒ 只有 V2b 这种
   **直接钉 AOA 形状**的出口才看得见（`readWorkbookRefWithoutCellsIsAllEmpty` /
   `readWorkbookRefPointingAwayFromCells` / `readWorkbookSheetWithoutRefHasNoHeaders` 三例）。
   落点在 `SheetJsRange.dimension()`（冒号检查）+ `accept()`（有效性检查）。
4. **数字的 JSON 写法**：`1e21` → `1e+21`、`1e-7` → `1e-7`、`0.1+0.2` → `0.30000000000000004`、
   **`-0` → `0`**（`JSON.stringify` 丢符号位）   ⇒ B 段的数值必须走 `JsNumbers.toString`
   或 `Json.numberText`，并且 `-0` 要专门放一例。
   ✅ **确认**，且 V2b 为此**新增了一个 JSON 节点类型** `core/json/JsNumberNode`（142 行）
   + `Json.jsNumber(double)` 工厂：`serialize` 用 `generator.writeRawValue(jsText())`，
   因为 Jackson 的 `DoubleNode` 走 JDK 的 `Double.toString` ⇒ `1e21` 会写成 `1.0E21`（同 #222）。
   ⚠ 补两条实测：`9007199254740993` 在**写入时**就掉精度成 `9007199254740992`（xlsx 存的是
   double），`NaN` 格的缓存值被 `aoa_to_sheet` 写成 `t:'e'` ⇒ 出口是 JSON `null`
   （`readWorkbookNanCellBecomesJsonNull`）。整值阈值是 `Math.abs(value) < 9.0e15`（不是 1e21）。
5. **`date1904` 在 raw 模式下不可观察**：同一个序列号 `45306` 在 `date1904:true` 的工作簿里
   原样输出 ⇒ 1904 只影响**格式化**（`cell.w`），而 `readWorkbook` 不格式化。
   ⚠ 推论：B 段**不需要** `date1904.xlsx` 夹具（2D-2 那批需要是因为它走 `sheet_to_csv`）。
   ✅ **确认**（`readWorkbookSampleDate1904KeepsSerial` 一例钉死：同一个序列号原样输出）。
   但夹具**还是造了一个** `sample-date1904.xlsx`——不是为了对拍 1904 语义，而是为了钉
   「Java 侧**没有**偷偷做 1904 换算」这件事本身。
6. **`.xls`（BIFF8）同一条路**：`readWorkbook` 对 `bookType:'biff8'` 的产物与 xlsx 同形
   ⇒ V2b 的 B 段要**同时**放 xlsx 与 xls 夹具（可复用 2D-2 的 `legacy.xls`）。
   ✅ **确认**（`readWorkbookBiff8SameShape` + `readWorkbookSampleLegacyXls` 两例）。
   ⚠ 但 `isPoiReadable` 放行的 label 恰好是 **3 个**（`zip` / `cfb` / `biff`），
   多一个少一个都会被 `VectorQaBinaryFormatsTest` 抓到（反向验证第 17 条）。
7. ⚠ **`readWorkbook` 对「不是 xlsx 的字节」会回落到同一套首字节分发**：
   `Buffer.from('a,b\nc,d\n')` → `{sheets:[{name:'Sheet1',headers:['a','b'],rows:[['c','d']]}]}`
   （**数字会是数字**，因为 `XLSX.read` 没拿到 `raw:true`），空 Buffer →
   `{sheets:[{name:'Sheet1',headers:[''],rows:[]}]}`，`null` → TypeError。
   ❌ **后半句证伪**（台账 **#231**）：`readWorkbook` 的 CSV 回落支确实存在（`readWorkbookCsvBytesFallsBackToDsvWithTypes`
   等 7 例照实记了 Node 的成功产物），但**「V2b 把 `readCsv` 的 `zip`/`cfb` 两支转交 POI」这个计划是错的**——
   Node 在这两支上**并不成功**：`zip` 支交给 SheetJS 自己的 zip 解析（真 xlsx 成功、坏 xlsx 抛），
   `cfb` 支交给 `parse_xlscfb`，**两条都不经过 POI 也不经过 `readCsv` 的那条路**；
   而 `readCsv` 因为 `type:'string'` 先 `bstrify`（把 `0xD0` 解出的 U+FFFD 重新按 UTF-8 编码成
   `EF BF BD`），**永远到不了 `cfb` 支** ⇒ V2a 的「明确拒绝」保持原样才是对的。
   ⚠ 另有一个**本条没预见的差异**（台账 **#230**）：Node 的回落支带 SheetJS 的**类型猜测**
   （`dsvTypeGuessSource`：`"TRUE"` → `t:'b'`、数字串 → `t:'n'`），所以同一个 CSV 字节串
   经 `readWorkbook` 得到的 AOA 里**数字是数字**、经 `readCsv` 得到的**全是字符串**
   ⇒ B 段的 7 例回落用例必须**逐例记 Node 的产物**，不能从 C 段推。
   ✅ 前半句（回落支的设计位置）确认：落在 **server 的 `PoiWorkbookReader` 之外**——
   守卫判定 `isPoiReadable` 在 core（`VectorQaBinaryFormats`），不可读的 label 直接抛
   `VectorQaTextFormatException`，**回落支复用的正是 core 里 V2a 的 `VectorQaCsv.parse`**（零新增）。
8. **公式格**：只有 `<f>` 没有缓存值 ⇒ **整格丢弃**（`Modelled.formulaWithoutCachedValue`
   已实现）；有缓存值 ⇒ 取缓存值（`{t:'n', f:'C3*2', v:0}` → `0`）。
   ✅ **确认**（`readWorkbookFormulaCachedValueWins` 一例，取的是 `cell.v` 不是 `cell.w`——
   ⚠ 这与 2D-2 的 `PoiXlsxTextExtractor` **正好相反**，后者取渲染值 `cell.w`）。
9. SheetJS 会**校验表名**（含 `: \ / ? * [ ]` 直接抛 `Error`）⇒ B 段不要造这种表名。
   ✅ **确认**（生成器因此没有这类夹具）。⚠ 连带一条 V2b 实测：`PoiWorkbookReader` **不 trim 表名**
   （`readWorkbookMultiSheetOrderAndNames` 钉住表序与原名；反向验证第 19 条「多 trim 一次」RED）。
10. **B 段的 golden 必须落 server 模块**（POI 只在 server），而 V2a 的 C 段在 core
    ⇒ `dump-vectorqa.js` 要加 `--server-out`（`dump-docparse.js` 已有「一次写三份」的先例），
    server 侧要有一份自己的 golden 读取夹具（`VectorQaGolden` 在 core，不能直接被 server 复用）。
    ✅ **确认并已交付**：生成器 1485 → **1730 行**，一次跑写**两份** golden
    （core 311 例 + server 40 例），server 侧夹具是 `VectorQaWorkbookGolden`（≈375 行，
    含 `compact(key)` 与 **16** 条 `*Source` 常量）。⚠ **README 的 bash 块必须补上
    `--server-out=…`**，否则新 golden 不在 `verify-goldens.sh` 的漂移门禁里（本轮已补）。

**十一条生成器纪律**（都是既有批次踩出来的）：

1. **向量语料必须确定性**：Node 侧用**自造 LCG**（`seed = (seed*1103515245+12345) & 0x7fffffff`）
   生成 float32，**不能用 `Math.random`**；生成的字节写进 golden，Java 读同一串。
2. **embedding 用脚本化假客户端**：与 3D-2b 的 `RecordingOffline` 同法——golden 每例存
   `script`（按调用序 pop 的应答，支持 `{error}` / `{dim:...}` / `{hitIndexes:[...]}` 三种非正常应答），
   两侧喂同一串字节 ⇒ 不存在「录制环境漂移」。
3. **子进程不进 golden**：Node 侧直接调 `worker.main(dir, runId)`、Java 侧注入
   `InProcessVectorQaWorker` ⇒ 对拍的是**计算与终态写入**，不是进程管理。
   进程管理另有一组**真 fork 的冒烟**（进 `04-integration-guide.md` §8 的冒烟清单，不进 golden）。
4. ⚠ 写路径全部用**一次性目录**（`--work-dir`），别碰真实 `data/`——遗留收口轮的 #219
   已经证明「读真实 `data/` 的生成器不适合进门禁」。（A 段已按这条做：`VECTOR_QA_DATA_DIR`
   指进 `--work-dir` 沙箱、跑完自删，已进 `verify-goldens.sh` 门禁。）
5. ⚠ **A 段实测补的两条纪律**（台账 #221）：生成器跑完要**逐条读 `throws`**——`name` 是
   `TypeError` 且 message 含 `is not a function` / `is not iterable` 的一律当**生成器自身缺陷**
   （A 段就这样废掉了 3 例：最要紧的 `writeReadRoundtrip` 只记了个 `undefined is not iterable`）；
   凡是「期望值是空表」或「期望值与入参无关」的用例，先怀疑**夹具根本没走到那条分支**
   （A 段的 prune 用例因为目录名尾巴只有 5 位、过不了 `TASK_ID_RE`，整例退化成空断言）。
6. ⚠ **`JSON.stringify` 装不下的值要显式编码**：`-0` / `NaN` / `Infinity` 分别变成
   `0` / `null` / `null` ⇒ f32 语料的这三个值在 `args` 与 `result` 里都走**字符串**
   （`Number(str)` / `Double.parseDouble(str)` 两侧同值，`String(v)` / `JsNumbers.toString`
   两侧同串）。F/G 段的向量语料沿用这条。
7. ⚠ **readdir 序不进逐字对拍**：能排序的都 `.sort()`；要钉「排序稳定」就压成一个**布尔**
   （两侧各自在自己的 readdir 序上反算一次稳定排序）。A 段的 `listTasks` 就是这么处理的。
8. ⚠ **D 段实测补的纪律：不记 Node 单侧事实**（台账 #224 的前置）。凡是「只有 Node 侧能观察、
   Java 侧只能硬编码」的量一律**不进 golden**——典型是 `Object.isFrozen(DEFAULT_CONFIG)`：
   记进去只会逼 Java 写一个 `return true;`，那是**假对拍**。改成两侧都可观察的不变量
   （例如「改 `DEFAULT_CONFIG` 后再取一次，值不变」），或者干脆只钉**导出面**
   （`textsExportsSource` 记整个 `module.exports = {…};` 块，钉住「`suggestIntent` 与 `cellText`
   是私有的」这个事实——两侧都能各自实现「不导出」）。
9. ⚠ **变异跑出 GREEN 的三分法判定**（台账 #224，D 段 4 处 GREEN 全靠它收敛）。GREEN 时先问
   「这个改动的**可观察产物**在本批语料里有没有被记下来」：
   ⓐ 产物**根本没进 golden** ⇒ 直接钉那个导出（D 段的 `uniqueTexts` 不去重就是这类）；
   ⓑ 产物进了 golden、但**这例入参让两支收敛** ⇒ 换/加入参把它们拉开
   （`splitLiteral` 丢尾部空段、`validateConfig` 的重复 ID 扫描位置，都是这类）；
   ⓒ 两支可**证明恒等** ⇒ 才允许登记为等价变异。D 段 24 处变异**没有一条落到 ⓒ**
   （C 段 46 处同样**没有一条落到 ⓒ**，5 处 GREEN 全是 ⓐ/ⓑ，见台账 #228）。
10. ⚠ **C 段实测补的纪律：对拍第三方依赖时，把依赖内部的关键函数原文抠进 golden**（台账 #225）。
    `readCsv` 的语义压根不在被测模块 `workbook.js` 里（后者只 3 行），而在
    `node_modules/xlsx/xlsx.js` 的四处 ⇒ 既有「抠被测模块源码」的做法对**依赖升级完全静默**。
    C 段因此加了 **8 条** `*Source`，其中 **6 条来自 `node_modules`**
    （`guessSepSource` / `dsvRawCellSource` / `dsvQuoteStripSource` / `dsvTailCellSource` /
    `readPlaintextSource` / `xlmlSniffSource`），累计 **19** 条。
    ⚠ 抠依赖源码要**连缩进一起抠**（xlsx.js 用 TAB）：`compact()` 会归一空白，
    但「抠的是哪一行」要靠原文才认得出来。
11. ⚠ **B 段实测补的纪律：造不出来的夹具要写成「造不出来」的理由，不能悄悄少一例**（台账 **#232**）。
    `XLSX.write` 永远输出**升序**的 `<dimension ref="A1:C9"/>` ⇒ 用生成器**造不出**
    ①「倒序 ref」（`B1:A2`）②「零个格子但有 `!ref`」③「单元格 dimension `ref="A1"`」
    这三种夹具。前两样只能靠**测试里手写 XML/内存工作簿**（`PoiWorkbookReaderTest`
    用 `XSSFWorkbook` + 直接改 `<dimension>` 造出倒序那例），第三样根本造不出来
    ⇒ 只能把 `dimregex` / 50 字符窗口 / `parse_ws_xml_dim` 有效性检查**三段源码抠进 golden**
    （`dimRegexSource` / `dimWindowSource` / `dimValiditySource`，V2b 为此把 server 侧
    机械抽取串从 13 加到 **16** 条）当早期信号。
    ⚠ 同理：**B 段 14 条首字节分支里只有 2 条可达**（夹具都是真 xlsx/xls），
    剩下 12 条只能用 Java-only 的 `VectorQaBinaryFormatsTest`（6 例）钉住
    `labelOf` 的穷举表——那 6 例的期望值是**机械照抄** `xlsx.js:23706` 的 `switch`
    再拿真 `XLSX.read` 逐条复核过的（`/tmp/v2b/realread.js`）。

### 7.1b 本机已有的真实语料（V0 侦察时发现，直接关闭了 OQ-5 的规模问题）

Node 仓库的 `data/vector-qa/tasks/vq-1793850544563-89f23f/`（**15MB**）是一份**跑完的真实任务**：

| 文件 | 大小 | 说明 |
| --- | --- | --- |
| `source.xlsx` | 77,528 字节 | 正是 `MAX_BODY_BYTES` 注释里提到的那份样例 |
| `texts.json` | 194,759 字节 | 抽取结果（373 个 ID / 1005 条文本 / 943 条去重） |
| `vectors.f32` | 3,862,528 字节 | = **943 × 1024 × 4**，可用来逐字节校验 f32 端序 |
| `vectors.index.json` | 37,514 字节 | `{dim:1024, count:943, texts:[…]}` |
| `similarity-matrix.csv` | 8.75MB | 任务级矩阵（`exact` 分支的产物） |
| `runs/run-…json` + `runs/run-…/` | — | 一个 `done` 的 `check` 运行，11 个明细文件共 **5211 行** |

实测结论：

- **量级**：373 ID / 1005 文本 / 943 去重 / dim 1024 ⇒ `U` 矩阵只有 **7.4MB**，
  两两对 **444,153**（离 `EXACT_PAIR_LIMIT=30M` 还差 **67 倍**）⇒ 生产走的是 **exact 分支**。
  `-Xmx1g`（§0 C3）对这个量级绰绰有余；最大的明细项是 `nearest` 1513 行。
- **用途**：① V9 的**本机端到端冒烟**语料；② 核对 `EmbeddingMeta` / `Consistency` 两个 interface
  的**真实键序**（这份数据显示 `provider: siliconflow`、`model: BAAI/bge-m3`、
  `cacheHits: 941`、`fetched: 2`、`consistency.rounded: 1`）。
- ⚠ **不提交进仓库**（15MB 太大）。提交进仓库的夹具走 `parity/build-binary-fixtures.js`
  的既有机制，新增一个**缩小版** `sample-vectorqa.xlsx`（确定性生成，与 2D-2 那 14 个夹具同法）。
- ⚠ 它是**真实 `data/`** 下的东西 ⇒ 按 #219 的教训，**不要**让任何 golden 生成器读它
  （只能当人工冒烟的输入），否则本机与 CI 的语料会分叉。

### 7.2 反向验证

- 目标 **≥ 60 处变异**，其中数值面 ≥ 25 处（夹取、插值、分箱、`round4`、累加精度、
  f32 端序、排序稳定性、`EXACT_PAIR_LIMIT` 分支、`HIST_BIN`、`defval` 范围、
  `pick` 顺序、`intParam` 边界、TTL、`position`、`isBusy`、matrix 生成条件、BOM、CRLF…）。
- 判定纪律沿用遗留收口轮：**`-Dtest=A,B` 用逗号**，且必须解析
  `target/surefire-reports/*.xml` 实证「预期的类跑了且 `tests > 0`」，否则记 `INVALID`
  （既不算红也不算绿）。「BUILD SUCCESS」不足以判定 GREEN——这条已经撞过三次。
- 每处 GREEN 都要给出判据：等价变异 / 夹具缺例 / 变异自身设计缺陷，**不许含糊**。
- **已落地**：V1a **14/14 真 RED**、V1b **24/24**（4 处第一轮 GREEN 全 ⓐ/ⓑ，见 #224）、
  V2a **46/46**（5 处第一轮 GREEN 全 ⓐ/ⓑ，见 #228）、**V2b 26 处 → 25 RED + 1 条可证明等价（ⓒ）**
  （4 处第一轮 GREEN：3 处 ⓐ 已补测转红、1 处 ⓒ，见 #233）、
  **V3a 46 处 → 45 RED + 1 条可证明等价（ⓒ）**（2 处第一轮 GREEN：1 处 ⓐ 补一行 `round4`
  语料后转红见 **#234**、1 处 ⓒ 见 **#235**）、
  **V3b-1 93 处 → 90 RED + 3 条可证明等价（ⓒ）**（第一轮 86 RED + 6 GREEN + 1 INVALID：
  2 处 ⓐ 补语料后转红见 **#242** / **#243**、2 处是**变异体自己的问题**见 **#244**、
  3 处 ⓒ 都给了「按产物证明」的判据）、
  **V3b-2 57 处 → 56 RED + 1 条可证明等价（ⓒ）**（第一轮 53 RED + 3 GREEN + 1 INVALID：
  2 处 ⓐ 改语料后转红见 **#246**（`kindOf` **只经占位词行可观测**）/ **#247**
  （区分「UTF-16 码元 vs 码点」的门槛必须**恰好等于**码元数）、1 处是**变异体自己的问题**
  见 **#248**（T04 交换两层循环后 `missingSummary.put(field.column(), …)` 掉出 `field` 的作用域
  ⇒ **编译不过**、`ran=0`，改写成「记录优先 + 另用一张 `tally` 汇总表」⇒ 值不变、只有行序变）、
  1 处 ⓒ 给了「按产物证明」的判据（T38：`kinds` 去重与否对 `LinkedHashMap` 的键序与值都无影响，
  差别只是 O(n²) → O(n)））、
  **V3b-3 96 处 → 92 RED + 4 条可证明等价（ⓒ）**（第一轮 83 RED + 13 GREEN：
  **9 处 ⓐ 补语料后转红**——`P08` sharedRows 的 text 平票那一级从没被走到（原语料两条的 `idCount` 是 4 与 3、第一级就分出胜负）、
  `P20` `mutual` 被 `rateHit` **整个掩盖**（原语料 evaluated 只有 1 ⇒ rate 1 ≥ 0.5）、
  `P26` `heavier` 四级链的**前两级符号总是一致**、`P32` 两条证据的 margin 要么都 null（`-Inf - -Inf` 是 NaN ⇒ 落到 text）要么都有值、
  `P40` 语料里 `kinds` 一律只有一个元素 ⇒ `join("/")` 与 `[0]` 同产物、`P45` / `P46` 两对 ID 的 `_sort` 前三位 / 前四位从没同时打平过、
  `P51` `lowMarginMax` 从没出现过需要 `round4` 的尾巴、`H05` `confused` 的插入序**恰好就是** ID 升序 ⇒ 「真排序」与「碰巧稳定」不可分；
  9 例语料逐条补齐后**全部转红**，见 **#251**。
  4 处 ⓒ 都给了「按产物证明」的判据：`P03`（单 ID 的文本恒在自己的等价组里 ⇒ `allEquivalent` 必为真 ⇒ `ids.size() < 2` 那道闸**永远轮不到**）、
  `P19`（`x.problems &&` 冗余：problems 为 0 ⇒ rate 必为 0，而 `pairWrongRatePct` 归一化下界是 1 ⇒ `0 >= 0.01` 本来就假）、
  `P37`（conflict 的 key 从 `(ka,kb)` 换成 `(kb,ka)`：`swap` 是**双射** ⇒ 分块与插入序都不变，而 tally 的内容恒取首条证据的 `(ka,kb)` ⇒ 产物恒等）、
  `B02`（`topK != 0 &&` 只影响 `tally.topkHits` 这个**被丢弃的值**：产物里 `topK` 为 0 时该键整个缺席 ⇒ 不可观测））。
  **V3b-4 74 处 → 70 RED + 4 条可证明等价（ⓒ）**（第一轮 61 RED + 13 GREEN：
  **8 处 ⓐ 补语料后转红**——`R05` 原语料里有 **6** 个 ID 各带 ≥2 条文本 ⇒ `intra.median` 恒非 null、
  「null 折成 0」那一支从没走到；`R07` 原有两例是「阈值 3 / 语料 4 对」（近似）与「阈值 30M」（精确）、
  **没有一例卡在 `interCount == exactPairLimit` 的边界上**；`R14` 原语料同 ID 的候选余弦**两两不等**；
  `R42` 原语料十条离群 gap 全在**一般位置**（`0.2911` / `0.2662` / `0.0834` / …/ `0.0005`）、
  没有一个**恰等于** `0.1` 或 `0.05`；`R45` 原语料**没有任何 ID 把同一条文本记两遍**；
  `R47` 原语料三份重复文本的 `idCount` **都是 2**（升序 == 降序）；`R49` 原语料 `minQueries: 3` 时
  **没有** ID 恰好 3 条查询；`R56` 原语料**每个 record 都有内容**（`ids` 与 `idsWithContent` 都是 11）
  ⇒ 补 **5 例**语料（C2 一例关掉 4 条、C3 两例、C4 一例、C5 一例；⚠ **只加不改**——C1 被 17 条
  用例共用，动它会让十几例一起漂）后重跑 **RED 9 / 13**、9 条全部转红，见 **#253**。
  **1 处是 golden 结构上照不到的编码盲区**——`R37` `rate` 的零除保护：`JSON.stringify(NaN)` 与
  `Json.jsNumber(NaN)` **都折成 `null`** ⇒ 逐字比永远抓不住，改由 **Java-only 断言**
  `rateIsNullWhenNothingEvaluated` 直接钉对象层（⚠ vector-qa 系列**第一处**这类变异：
  凡产物要过 JSON 的量，`NaN` / `Infinity` / `-0` 三个值都得另想办法，`-0` 已由 `jsnum` 字面量解决）。
  4 处 ⓒ 都给了「按产物证明」的判据：`R02`（`normalizeConfig` 就是 `kind: str(f && f.kind) || column`
  ⇒ 归一之后 `kind` **永不为空串**，那一支不可达）、`R09`（`j == i` 立刻被「同 ID 跳过」那条
  `continue` 吃掉 ⇒ 计数与取值都不变）、`R27`（`buildDataset` 对零范数**直接抛错** ⇒ U 的每行都是
  单位向量 ⇒ 余弦恒有限 ⇒ 比较器**拿不到 NaN**；`outlierRows` 的 gap 与 `duplicateRows` 的
  `idCount` 同理恒有限）、`R29`（`names` 由 `rec.name || ''` 建 ⇒ **永不为 null**，而
  `bestOther.id()` 必是某个 record 的 id ⇒ 必在 `names` 里））。
  **V3b-5 89 处 → 86 RED + 3 条可证明等价（ⓒ）**（第一轮 85 RED + 4 GREEN：
  **1 处 ⓐ 是「断言缺口」而不是「语料缺口」、补一条断言后转红**——`M03` 把 `widen` 的
  `List.copyOf(columns)` 换成 `new ArrayList<>(columns)`：Java-only 断言 1 只钉了**源表**
  （`NEAREST_COLUMNS` / `BY_ID_COLUMNS` / `LOO_BY_ID_COLUMNS`）不可变，**没钉抬进
  `DETAIL_COLUMNS` 的那 11 份副本** ⇒ 补一段 `DETAIL_COLUMNS.forEach` 的 `remove(0)` /
  `set(0, …)` 断言后 **M03 RED**（连带 `columnGetAndPlainAreExclusive` /
  `detailLookupRejectsUnknownTable` 也红，因为那两条同样读 `DETAIL_COLUMNS` 里的列），见 **#256**。
  ⚠ 共性同 #253：**性质类断言（不可变 / 有序 / 纯函数）必须逐层钉**——源表不可变 **≠** 副本不可变。
  3 处 ⓒ 都给了「按产物证明」的判据：`N01` / `N02`（`BY_ID_COLUMNS.accuracy` 与 `pairs.maxRate`
  两处 getter 去掉 `pct`：`pct` 只把 nullish 折成 `''`、非空值**原样返回**，而 `toCsv` 的每个值
  **都要过 `csvCell`**，`csvCell(null)` 与 `csvCell('')` **都给空串** ⇒ 字节级恒等。⚠ 但 `pct`
  **仍必须照抄**：`BY_ID_COLUMNS` 是**跨文件共享**定义（`evaluate.js:167` 的 `oosById` 也
  `concat` 它），且「有没有 getter」本身就是 K 段钉住的契约 ⇒ **V4 落地 `evaluate.js` 时这条
  getter 会在另一条路径上变得可观测**。✅ **这条预言已在 V4 兑现**：`display` 走
  `get ? get(r) : r[key]` 而**不过** `csvCell` ⇒ `null` 与 `''` 在 J4 的投影里**可区分**，
  **N01 由 ⓒ 转 RED**；而 `pairs.maxRate` 那处仍只有 CSV 一条路径 ⇒ **N02 仍是 ⓒ**）、`I02`（`loo.topk` 的得分把模板插值换成 `csvCell`：
  `topk[].score` **恒非 nullish**——`topList` 是 `score: round4(e.score)`、`round4` 只对 nullish
  返回 `null`，而 `rankIds` 的三种聚合 `e.max` / `e.sum / e.n` / `e.votes / aggregateK`
  **都是算术表达式** ⇒ 最差是 `NaN`（`aggregateK == 0` 时）而 `NaN` **不是** `null`；
  且 JS 数字串不含 `"` / `,` / 换行 ⇒ `csvCell` 的加引号支不可达 ⇒ 恒等）。
  ⚠ **I02 与 B10 的对照**是这一批最有价值的一条判据示范：**同一个手法**（模板插值 → `csvCell`）
  在 `evidenceText` 上是 **RED**（`ownScore` / `otherScore` **真的可以是 `null`** ⇒ Node 写字面量
  `null`、变异体写空串，**分支可达**），在 `topk` 上是 ⓒ（分支**不可达**）⇒ 判据靠
  「入参能不能取到 nullish」，不是「看起来一样」。
  ⚠ 本批**没有「补语料后转红」的条目**：C6 那三例是**写 golden 时**就为「三条分支在 C1 上
  不可达」补的（`conflictText` 的长度 ≥2 支 / `sharedTexts` 非空支 / `placeholderTexts` 命中支）
  ⇒ 反向验证开跑时这三条分支**已经有看守**（`A05` / `A06` / `L04` 都是 RED）。
  ⚠ 另记两条 **harness 事故**（**#257**）：跨 turn 的后台扫描进程被杀 ⇒ 变异体 `BOM = ""`
  **残留在源文件里**（靠核对 md5 `2503d73a…` 发现、从备份还原；harness 那道「比对 `backup/*.java`、
  不一致就 `ABORT`」的闸只在**下一次**开跑时生效，挡不住「这一轮已经带着变异体交付」）；
  E07 让测试类的 `countOf(haystack, "")` 步长为 0 ⇒ **测试 JVM 死循环、`mvn` 永不返回**
  （修法是 `countOf` 加空串闸 + harness `run()` 加 `timeout=600` ⇒ verdict 打成 `TIMEOUT(!!)`）。
  累计 **476 → 565 处** = **548 RED + 17 ⓒ**，「跑绿先怀疑夹具」累计 **99 → 103**。
  ⚠ **V3b-2 另有一条不属「跑绿」的夹具缺陷（台账 #245，新立生成器纪律 13）**：
  生成器把 `placeholders` 当 `[column, value]` 二元数组传 ⇒ Node 读 `p.column` 得 `undefined`
  ⇒ **`JSON.stringify` 静默丢掉整个键** ⇒ golden「合法却错」，把「Java 多写两个键」钉成了缺陷。
  它是 **Java 侧先红**（方向与 ⓐ 相反），而且**漂移门禁照不出来**（两份 golden 都可复算）
  ⇒ 现在生成器里有一道**递归**的 `assertNoUndefined(value, path)`，每编码一份产物就断言一次。
  ⚠ 推论：**门禁绿 ≠ 语料对**，它只证「可复算」，不证「语义是我以为的那个」。
  ⚠ **V3b-1 新立「反向验证纪律 3」：变异体跑绿时先怀疑变异体，其次才怀疑语料**（台账 **#244**）。
  93 条里有 2 条是坏的——**E01** 把 `null` 兜底换成 `List.of(List.of())`（一个空组在循环体里
  三个内层循环全跑零次 ⇒ 与「直接返回空索引」**可证明等价**，等于没测）、**C05** 写了
  `new LinkedHashSet<>(kinds)` 而那个文件**没有 import** `LinkedHashSet` ⇒ **编译不过**
  （`ran=0`，记 INVALID 而不是 RED）。两条都在**假装**参与统计。判据：① `ran` 必须 > 0；
  ② 变异必须**可观测**——若能用「按产物证明恒等」说清就登记 ⓒ，否则换一条真的变异。
  ⚠ `--preflight` 只查**锚点唯一性**，查不出这两类，所以每条 GREEN / INVALID 都必须人工定性。
  ⚠ **V3a 撞的判定坑与 V2b 同源但反向**：`maths` 这一段被**两个测试类共享**
  （`VectorQaDatasetTest` 拿 F1 的 13 例、`VectorQaMathsTest` 拿 F2–F9 的 42 例），
  而 JUnit **不保证跨类顺序** ⇒ 夹具里加了 `assertPrefixCovered(section, expected, prefixes…)`
  守卫，两个类各自断言「我这一份前缀清单恰好覆盖 `maths` 段的 N 例、且不重不漏」，
  否则日后往 F 段加例时会**静默漏测**（加进 golden 却没人跑）。
  ⚠ **V2b 新撞的一条判定坑**：`-Dtest=…` 里若混了 core 与 server 的类，
  而变异打在 **core 文件**上，reactor 会**停在 core**（core 的测试红了）⇒ server 的报告
  **根本不生成** ⇒ `EXPECT` 里那两个 server 类「没跑」被判 `INVALID`（既不算红也不算绿）。
  ⇒ **`EXPECT` 必须与变异文件所在模块匹配**：`mutv2b.py` 只选 server 的两个类
  （core 侧无匹配测试 ⇒ `-Dsurefire.failIfNoSpecifiedTests=false` 让 core 直接过 ⇒ reactor 继续），
  打在 core 的第 20 条另用 `mutv2b_20.py`（`TESTS=VectorQaBinaryFormatsTest`）单跑。
  这条与「BUILD SUCCESS 不足以判定 GREEN」是同一类错误的另一面。

**V4（`evaluate.js` 的库外评测，J 段 44 → **53** 例）**：**115 处 → 109 RED + 6 条可证明等价（ⓒ）**
  （第一轮 **99 RED + 16 GREEN**：16 条里 **10 条是语料缺口** ⇒ 补 **9 例** golden 后**全部转红**、
  **6 条给出等价证明**；累计 **565 → 680 处** = **657 RED + 23 ⓒ**，
  「跑绿先怀疑夹具」累计 **103 → 119**）。
  ⚠ 变异体打在**三个源文件**上（`VectorQaEvaluate` 为主，另含 `VectorQaCsvExport` /
  `VectorQaChecks` 的**复用面** N01–N06）⇒ `TESTS=` 选了 **5 个同模块的 core 类**
  （`VectorQaEvaluateTest` / `VectorQaCsvExportTest` / `VectorQaChecksRunTest` /
  `VectorQaPairsTest` / `VectorQaRankingTest`，每条实跑 99–100 例 / 约 20 s）。
  ⚠ **补的 9 例逐条实测了「是哪一例抓住的」**——另跑一轮从失败消息里提取
  `golden.evaluate.<用例名>` 的 harness，**不靠设计意图推断**：
  `parseTestsetNoValidQuery` **一例关三条**（J11 / J12 / K15）、`parseTestsetSingleSkippedRow` → J17、
  `parseTestsetNullCellsCountAsSkipped` → J05、`parseTestsetHeaderMatchIsExactNotSubstring` → J07、
  `parseTestsetUnknownIdsExactly20` → J14、`runEvaluateNoNegatives` → E03、
  `rejectionSweepFractionalHiBounds` → F04、`runEvaluateMultiFieldLibraryMean` → B01。
  ⚠ **为什么补语料而不是改断言**：这 10 条看守的都是**真实分支**，只是既有语料**取不到让它们
  分道的入参**——`if (skipped)` 的**真值判** vs `> 1`（既有语料跳 3 行 ⇒ 同真）、
  `unknown.size > 20` 的**严格大于** vs `>=`（既有语料 25 个 ⇒ 同真）、
  `negatives.length ? rejectionSweep(…) : []` 的**假支**（既有测试集都含负样本）、
  `ceil(max*100)+1` 在**两位小数**下与 `floor` 同值（`0.9*100 === 90`）、
  `String(null)` 是字面量 `null` 而**不是**空串（既有「全 nullish 行」用的都是 `undefined`）……
  改断言等于把「分支存在」这件事从契约里**删掉**；补语料是**只加不改**。
  ⚠ **两条夹具缺陷（#259）**——都不是「Java 写错」，而是「golden 合法却什么都没观测到」：
  ① 生成器把 `runEvaluateWideLibraryVote` 的投影写成 `result.summary.judged`，而 `runEvaluate`
  用 `...judged` **展开** ⇒ 产物上压根没有 `judged` 这个键 ⇒ `assertNoUndefined` 抛错 ⇒
  整例被记成一条 **`throws`**（`message` 是**生成器自己的**文案，不是 Node 的）⇒ Java 侧
  `assertThrows` 只要求「抛了」⇒ **照旧全绿**。与 **#245** 同源而**方向相反**（那次是
  `JSON.stringify` **静默丢键**，这次是**断言把整例改判成 throws**）⇒ **新立一条读盘纪律**：
  `throws` 用例的 `message` **必须人读一遍**，凡是「产物里出现 undefined」这种生成器自己的
  文案混进 golden，就是投影写错了。
  ② **B01（`libraryIdx` 去掉 `break`）在 C1 上结构性不可观测**：`extractTexts` 的 `byText` 是
  **按行（按 ID）**建的（`texts.js:216`）⇒ C1 的「人工客服」是 H 的 `问题` 与 I 的 `答案`
  **两个各自单列**的 item（`fields` 各只有一个元素）⇒ 去不去 `break` 产物**完全一样**。
  要造出 `fields` 有两个元素的 item，必须**同一个 ID 的两列写同一条文本** ⇒ 新语料 **MF1**；
  且**只有 `topkMean` 观测得到**（`max` 与位置无关；`vote` 下 A 两例都拿满 `aggregateK` 票——
  用 Node 副本把 `filter` 换成 `flatMap` 模拟「去掉 break」实测过：`vote SAME? true`、
  `topkMean SAME? false`）。⚠ 教训：「**同一条文本出现在两列**」有**两种读法**（跨 ID / 同一个
  ID 的两列），开工包按前一种选语料 ⇒ 白跑一轮。
  ⚠ **6 条 ⓒ 的判据**（详表见 `03-parity-testing.md` §3.36）：`A04`（`names` 由
  `rec.name || ''` 建 ⇒ 恒为字符串，且 `top1.id` 恒在 `names` 里 ⇒ 兜底**不可达**）、
  `A05`（`cosineToRows` 的累加器是 `let s = 0`（**+0** 起）⇒ `+0 + x` **永不产生 `-0`**，
  加上零范数直接抛错与 clamp 到 `[-1,1]` ⇒ **恒非 NaN** ⇒ 裸减法与 `Double.compare`
  **同号恒等**；比 V3b-4 的 **R27** 多用到「恒非 `-0`」这一半，红线 #6 的口径**仍然照抄**）、
  `G03`（`precision === 0` 时 `round4(2*0*recall/(0+recall||1))` 也是 **0** ⇒ 两支恒等）、
  `G04`（`precision` 为真 ⇒ `> 0`，`recall ≥ 0` ⇒ 分母恒 `> 0` ⇒ 兜底**不可达**）、
  `I01`（尾随空串随后被 `.map(trim).filter(Boolean)` 丢掉 ⇒ 产物恒等；⚠ 但 `-1` **仍必须留**，
  它是「尾随分隔符」这一档在 Java 侧的**唯一可观测性来源**）、`J04`（唯一消费者是
  `hasNonBlankCell` 的 `isEmpty()`，`"undefined"` 与 `"null"` **都非空** ⇒ 与 **J05** 方向相反：
  那条把「非空」改成「空」⇒ RED）。
  ⚠ **N01 由 ⓒ 转 RED**（**#256** 的预言**兑现**）、**N02** 本轮也是 RED ⇒ V3b-5 留下的
  3 条 ⓒ 现在只剩 **I02** 一条；判据提炼成一句：**「同一条 getter 有几条消费路径」决定它
  可不可观测**（同一条变异在 K 段只有 CSV 一条路径 ⇒ ⓒ，在 J 段多了 `display` 那条 ⇒ RED）。

**V5（`embed.js` 的分段向量化，E 段 73 → **79** 例）**：**118 处 → 106 RED + 6 条可证明等价（ⓒ）
  + 3 条不可达的防御分支（ⓓ）+ 3 处「变异面已消除」**（第一轮 **114 处 → 97 RED + 17 GREEN**；
  第二轮 **18 处 → 9 RED + 9 GREEN**；累计 **680 → 798 处** = **763 RED + 29 ⓒ + 3 ⓓ + 3 消除**，
  「跑绿先怀疑夹具」累计 **119 → 125**、Java-only 累计 **106 → 108**）。
  ⚠ 变异体只打在**两个源文件**上（`VectorQaEmbed` 为主，另含 `VectorQaException` 的
  `jsString()` / `code` / `statusCode` 面）⇒ `TESTS=` 只选 **`VectorQaEmbedTest` 一个同模块 core 类**
  （每条实跑 6 个方法 / 79 例 / 约 12 s，是十一批里**最快的一轮**）。
  ⚠ **第一轮 17 条 GREEN 的定性拆成四堆**，这也是本轮与 V4 最大的不同——
  V4 那 16 条里只有「语料缺口」与「ⓒ」两类，V5 多出**第三类 ⓓ（防御分支不可达）**
  与**第四类「变异面已消除」**：
  ① **6 条语料缺口** ⇒ 补 **6 例** golden（E3 **+5** / E5 **+1**）后**全部转红**，
  第二轮逐条复跑实测确认（`embedAllResumeMissOnHashCase` 抓住 `hash` 比较的**大小写敏感**、
  `…MissOnModelTypeCoercion` 抓住 `model` 的**类型强制**、`…MissOnVectorsLonger` 与
  `…MissOnVectorsObjectSameSize` 一起抓住「长度相同」判据里 **`Array.isArray` 与 `.length` 缺一不可**、
  `…HitRowsCarrySegmentBase` 抓住 `hitRows` 的**段基址偏移**、
  `embedConsistencyRoundedIntegralInMessage` 抓住抽检文案里 `rounded` 的**整数样模板插值**）。
  ② **6 条 ⓒ（可证明等价）**，判据逐条写在下面。
  ③ **3 条 ⓓ（防御分支不可达）**：`F12`（被抽检文本越界的兜底）、`J04`（`orNull` 缺键）、
  `J02b`（`configuredDim` 缺键时兜 `0`）。判据是**同一个**：`tools/embedding-service.js:290–307`
  的 `verifyEmbeddingConsistency` **四个出口恒含 `similarity` / `rounded`**，`hitIndexes` 由
  `EmbeddingService` 保证落在段内；且 Node 侧真跑出这些分支的话产物会带 `undefined`
  ⇒ 直接撞生成器**纪律 13** 的 `assertNoUndefined` ⇒ **结构上不可能入语料**。
  ⚠ ⓓ 与 ⓒ 的区别要记清：ⓒ 是「变异体与原码**在全部可达输入上恒等**」，ⓓ 是「变异体看守的
  **那条分支本身不可达**」——两者都不该改断言，但 ⓓ 还额外说明**这条防御代码是白写的**
  （V5 选择**照抄不删**，因为删了就与 Node 的字节级形状分叉，且 V7 的宿主接线可能让 `EmbeddingService`
  换一个实现 ⇒ 防御仍在契约内）。
  ④ **3 处「变异面已消除」**——这是本仓**新立的一类处置**：变异体跑绿的原因不是等价、
  也不是不可达，而是**那段代码在反向验证之前就已经被改掉了**，于是**变异面本身不存在**：
  `A03`（`segmentHash` 的空值兜底：原写 `"undefined"`，本轮改成与 JS 逐字一致的**字符串拼接**
  ⇒ 折成 `"null"`；另补 `A03a` / `A03b` / `A03c` **三处替代变异体**，**全 RED**，由新的
  Java-only 断言 `assertSegmentHashNullSemantics` 钉住）、`A10`（`PARTIAL_DIR_NAME` 是与
  `VectorQaStore.partialDir` 重复的**死常量**、全仓零引用 ⇒ **已删**）、
  `J02`（`numberOf` **已删**，`configuredDim` 直接用 `JsonValues.jsNumber(status.get("dim"))`
  ⇒ **变异体的行为被采纳为正确实现**：缺键给 **NaN** 与 JS 模板插值同形，原先兜 `0` 反而分叉）。
  ⚠ **6 条 ⓒ 的判据**（详表见 `03-parity-testing.md` §3.37）：`C07`（`saved` 的存在性判据换成
  `!= null`——后续 `saved.get("hash")` 对 `NullNode` **必返回 null** ⇒ 同样不命中）、
  `C09`（`isArray(hitIndexes)` 换成 `truthy(hitIndexes) && isArray(...)`——`JsonValues.truthy([])`
  为**真** ⇒ 与裸 `isArray` 同形）、`E05`（`actualDim` 取**最后一行**——第二个析取项生效时
  `dims.size() <= 1` ⇒ **全部行等长**，取哪一行都一样）、`J03`（`orEmptyArray` 换成 `isArray`
  三目——入参**只可能是数组或缺失**两种形状）、`J05`（`sameNode` 在两侧都不存在时判 `false`
  ——`status.model` **恒存在** ⇒ 不可达）、`J07`（`jsString(model)` 换成 `asText()`
  ——`embeddingStatus().model` 的**契约就是字符串**）。
  ⚠ **两条 harness 事故（#262）**：① **跨 turn 的孤儿扫描进程**——V3b-5 那轮的
  `python3 /tmp/v3b5/mut/mutv3b5.py` 在交付后**一直活着**（沙箱内 `ps` 看不见，PID namespace 隔离），
  用户手工 kill 掉它阻塞中的 surefire 子进程后，它从阻塞里返回、跑完剩下 **89** 处（全 `INVALID`、
  `RED 0 / 89`、`EXIT=0`），期间**每 25 s 把 `VectorQaCsvExport.java` 还原成它自己那份 22:50 的旧备份**
  （668 行、`joinTopk` 还是 `private`）⇒ core 编译不过（`VectorQaEvaluate.java:946` 调它，
  V4 已放宽成包内可见）。靠核对 **5 个源文件 md5** 发现、从 `/tmp/v4/mut/backup/` 还原成
  **正确的 673 行版**。⇒ **新立一条纪律**：每批收尾前**必须核对被扫源文件的 md5**，
  且**长任务绝不 `nohup &`**（本轮 nohup 起的扫描随父 shell 僵死、日志 0 字节、
  源文件停在被变异状态）；`exec_command` + `write_stdin` 轮询**在同一 turn 内跑完**。
  ② **`mutv4.py` 末尾的 `RED x / y` 计数器是坏的**（判据写成 `endswith("RED")`，
  而实际行是 `RED rc=1 …` ⇒ 恒假）⇒ `mutv5.py` 改成 `startswith("RED")`，
  两轮日志的 `RED 97 / 114`、`RED 9 / 18` 都是**修好之后**的数。
  ⚠ 教训提炼：**「跑绿」有四条出路，不是一条**——语料缺口（补语料）/ 可证明等价（登记 ⓒ）/
  分支不可达（登记 ⓓ）/ 变异面已消除（登记并说明代码怎么改的）。V4 只用到前两条，
  V5 第一次四条全用；**只有第一条需要动 golden，后三条都是「据实登记」**，
  把它们混成一条「等价证明」会让台账失真（ⓒ 说的是「测试没白写」，ⓓ 说的是「代码白写了」，
  消除说的是「代码已经改对了」）。

**V6（`worker.js` 的计算子进程，M 段 **52** 例）**：**130 处 → 124 RED + 5 条可证明等价/不可达
  + 1 条变异体自身编译不过**（第一轮 **106 RED + 23 GREEN + 1 INVALID**；累计 **798 → 928 处**
  = **887 RED + 33 ⓒ + 4 ⓓ + 3 消除 + 1 无效变异**，「跑绿先怀疑夹具」累计 **125 → 143**）。
  ⚠ 变异体打在 **7 个源文件**上（core 的 `VectorQaWorker` / `VectorQaWorkerMain` / `VectorQaTexts` /
  `VectorQaRunParams` / `VectorQaVectors` + server 的 `ForkedJvmVectorQaWorker` /
  `InProcessVectorQaWorker`），按文件分七组：**W 46 / M 28 / V 3 / T 7 / R 9 / F 31 / I 6**。
  ⚠ **23 条 GREEN 里 18 条补断言后转红**（定向复跑逐条验过 **`RED 18 / 18`**），
  其中 **11 条是同一个新根因**：「**拿被测常量当期望值**」的自引断言——测试写
  `isEqualTo(SomeClass.CONSTANT)`，常量被改错时**断言与 fixture 一起跟着错**、测试照样绿。
  此前各批也大量这么写，但那些常量本身被**机械抽取串**钉着（改了就与 Node 源码串不符 ⇒ 会红）；
  V6 这六个常量（`ERROR_USAGE` / `STATUS_FAILED` / `EXIT_FAILED` / `PROPERTIES_LAUNCHER_ENTRY` /
  `PROPERTIES_LAUNCHER_CLASS` / `LOADER_MAIN_PROPERTY`）**没有对应的抽取串**
  （Node 侧压根没有 `PropertiesLauncher`）⇒ 自引断言在这里**第一次失去了外部锚**
  ⇒ **新立一条测试侧纪律**（「**字面量纪律**」，⚠ 它**不占**「生成器纪律 1–14」那个编号序列）：
  凡是「Java 侧独有、无机械抽取串可对」的常量，测试的期望值一律写**字面量**、不许引被测常量。
  另 **5 条**是「V6 新加的方法没有被任何测试引用」（`W07`–`W09`、`V02`、`V03`）、
  **3 条**是「逻辑在 `private static` 或 `ProcessBuilder` 的副作用里，测试够不着」
  （`F21` / `F24` / `F25` ⇒ 一律**抽包内 seam**：`parentRefOf` / `applyChildEnvironment` /
  `handleStdoutLine` / `tryParse`，⚠ **不是**放宽到 `public`）、**1 条**是「夹具用
  `"y".repeat(100)` 填充 ⇒ 首尾同字，头截与尾截结果一样」（`F27` ⇒ 换成可区分的
  `"ABCDEFGHIJ" + "y".repeat(90)`）。
  ⚠ **5 条登记保留**：`W11`（种子记录已含 `startedAt:null` ⇒ `put` 不移动既有键、`pid` 是新键，
  两种顺序都追加在末尾）/ `W36`（变异面被夹具吸收：两侧都在回调里立即拷贝）/
  `I05`（变异体是**加** `setDaemon(false)`，而原码压根没调 `setDaemon` ⇒ 空操作）/
  `F08`（去掉 `Files.isRegularFile` 后 `new ZipFile` 抛 `FileNotFoundException`，
  既有 `catch (IOException)` 已折成 `false`）四条 **ⓒ** + `F31`（cancel 直接 SIGKILL）一条 **ⓓ**。
  ⚠ **1 条无效变异**：`M19` 的变异体**自身编译不过**（把 `VectorQaWorker.MESSAGE_PROGRESS` 当
  `VectorQaWorkerMain` 的常量用）⇒ `ran=0` 判 `INVALID`，不计入 RED 也不计入等价。
  ⚠ **harness 事故第三次撞同一根因**（#257 ① / #262 ① / 本轮，台账 **#266**）：`exec_command` 的
  session 被回收时 `python3 mutv6.py` 变成**宿主机上的孤儿进程**、继续每 25 s 把源文件还原成
  它自己那份旧备份，而沙箱内 `ps` / `pgrep` **看不到它** ⇒ **纪律：反向验证扫描必须在同一个
  turn 内跑完**（`exec_command` + `write_stdin` 轮询），**绝不 `nohup &`**。

**V7 + V8（`routes/vector-qa.js` 的 HTTP 路由面，L 段 **182** 例）**：**92 处 → 86 RED
  + 2 条可证明等价（ⓒ）+ 4 条无观测点（ⓓ）**（第一轮 **74 RED + 18 GREEN**；第二轮把那
  18 条**全部改用全面复跑** ⇒ **2 条转红**；第三轮补断言之后复跑 12 条 ⇒ **`RED 12 / 12`**；
  累计 **928 → 1020 处** = **973 RED + 35 ⓒ + 8 ⓓ + 3 消除 + 1 无效变异**，
  「跑绿先怀疑夹具」累计 **143 → 155**）。
  ⚠ **V7 与 V8 合并成一轮记账**：V7 是移植，V8 是**纯验证批**（**零语料改动** ⇒
  三份 golden 的 md5 **逐字未变**，是 vector-qa 系列第一个「一行 golden 都没动」的批次）。
  ⚠ 扫描面 = V7 落地的 **13 个源文件**，其中**包含测试夹具 `VectorQaRoutesGolden`**
  ——**本仓第一次把夹具也列进扫描面**：L 段的时序与沙箱归一全在夹具里，
  它写错了一样会让 182 例「合法却错」。
  ⚠ **本轮新立两条纪律**：
  ① **「测试面纪律」**——`GREEN` 先怀疑**测试面选窄了**、再怀疑夹具。`V8-G05` 与 `V8-D10`
  第一轮分别只跑 `ServerConfigurationWiringTest` 的 **5** 例与 `VectorQaDetailRowsTest` 的
  **8** 例，换成不带 `-Dtest` 的**全面复跑**之后，一个被 `inProcessFailureWritesTerminalRun`
  抓住、一个被 L 段的 `routes` 对拍抓住 ⇒ 与 V2b 那条「reactor 停在 core ⇒ server 报告
  不生成」是**同一类错误的第三面**（那一面是「假 INVALID」，这一面是「**假 GREEN**」）。
  ⚠ 全面复跑约 **1.8 min/条**，只对**判不清的少数几条**用。
  ② **「跑红也要先怀疑夹具」**——一条 RED 必须能说出「**是哪个断言、为什么这个变异会让它红**」。
  `V8-G05` 那条 RED 的凶手**根本不是变异体打红的**，而是一条 **V6 就带着的竞态 flaky 用例**：
  `InProcessVectorQaWorker` 的 `await()` / `exit()` 挂在 `finished` 闩上、`alive()` 却挂在
  `thread.isAlive()` 上（闩在 worker 主体的 `finally` 里落下、线程还要再过一会儿才真死）；
  同一份**未变异**源码单跑 **8** 次挂 **2** 次、且两次挂在**不同**的断言行上（`:255` / `:345`）
  ⇒ 根因修成三个方法**挂在同一个栅栏上**（`alive()` = `finished.getCount() > 0`），
  改完 **14 / 14** 全绿（台账 **#270**）。⚠ 与「跑绿先怀疑夹具」互为反面：
  那条说的是**绿了不一定对**，这条说的是**红了不一定对**。
  ⚠ **12 条转红的处置**：**2 条**靠改判测试面、**10 条**靠补 **7 条断言**
  （`1961 → 1968` 例，测试类仍 **178** 个）+ **抽 1 个包内 seam**
  （`VectorQaDetailRows.jsonValue` 从 `private static` 放宽到**包内可见**，纪律同 V6 的
  `tryParse` / `parentRefOf` / `handleStdoutLine`；⚠ **14 张表的列定义里没有一个 getter
  交出裸 `Boolean`**——唯一的布尔字段 `OutlierRow.looWrong` 已被列的 getter 翻成
  「是 / 否」文案 ⇒ `D09` / `D10` / `D11` 三支靠语料**够不着或照不全**）。
  ⚠ 最贵的一条判据是 **`V8-G03`**：**走容器永远照不到** `DataPaths.vectorQaTasksDir()` 的
  `.normalize()`——实测 **Spring Boot 的 binder 在 `String → Path` 时自己就归一过了**
  （`/a/elsewhere/../nested` 绑进来是 `/a/nested`；用 `Binder` + `MapConfigurationPropertySource`
  单独跑过一遍实证）⇒ 断言必须**绕开容器**直接 `new DataPaths(properties)`。
  同一个根因也让 **`V8-G04`** 成为 ⓒ（binder 对非 `String` 类型**把空串折成 `null`** ⇒
  `setDataDir` 的 `isEmpty()` 那一支在**容器路径上是死支**，而既有用例早就断过「空串折 null」
  却照样绿）。⚠ 两处都**照抄不删**：形态 B（`@Import` 并入平台）里宿主用 Java 代码
  直接调 setter 时靠它们 ⇒ **「容器路径」与「直接调用路径」的可观测面不一样**，
  这是本轮提炼出的判据。
  ⚠ **2 条 ⓒ**：`V8-T01`（`start()` 不再 `reconcileAll`——它的**唯一观测点** `GET /tasks`
  自己就先 `prune()` 再逐任务 `reconcileTask(t)` **且会落盘** ⇒ 变异面被观测路径吸收）、
  `V8-G04`（同上）。**4 条 ⓓ**：`V8-J03`（golden 的 **21 处 `activity`** 里 `runs` **恒为 `[]`**）、
  `V8-L09`（`terminate` / `destroy` / `cancel` **从没在线程活着时被调用过**）、
  `V8-H03` / `V8-H04`（改的是**夹具**的 `CHILD_EXIT_DELAY_MS`，跑绿**不等于等价**——
  去掉延时只是把竞态窗口关小、让判定变**不稳定**）。
  **四类相加恒等于 92**（`86 + 2 + 4`），⚠ 本批**没有「补语料」那一类**（零语料改动）。

**V8b（父进程关停面：`VectorQaMaintenance` 的 shutdown hook + `VectorQaJobRegistry.cancelAllInFlight()`）**：
**17 处 → 15 RED + 2 处「变异面已消除」**（第一轮 **16 RED + 1 GREEN**；累计 **1020 → 1037 处**
= **988 RED + 35 ⓒ + 8 ⓓ + 5 消除 + 1 无效变异**，「跑绿先怀疑夹具」累计 **155 → 156**）。
⚠ **这一面刻意不进 golden**：Node 的 fork 子进程靠 `process.on('disconnect')` 自己退
⇒ 父进程侧**没有对位物**、没有 Node 产物可逐字比 ⇒ 本批**零语料改动**、三份 golden 的 md5
**逐字未变**，验收 = `VectorQaMaintenanceTest` 的 **9 例**（**Java-only**、443 行）+ 这 17 处。
⚠ 扫描面只有**两个源文件**（`VectorQaMaintenance` / `VectorQaJobRegistry`），
测试面 = `VectorQaMaintenanceTest,ServerConfigurationWiringTest`（**17 例**）。
⚠ **那条 GREEN 的处置是「删代码」而不是「补断言」**：`M07`「去掉『只取消一次』的闸门」跑绿
⇒ 复盘发现闸门**没有收益**（`cancelAllInFlight()` 天然幂等：第二路进来时两条队列已空、
`runActive` 已由 waiter 线程清掉 ⇒ 返回 **0**、连日志都不打），反而**留一个洞**——
两路之间**新排进来**的作业会永远没人取消，正好留下本类要消灭的那个孤儿
⇒ **把闸门删掉**，`M07` 与随它一起消失的 `M09`（闸门的复位）**两个变异面已消除**
（`--preflight` 报 `ANCHOR-BAD count=0`），`M04` / `M08` 复跑**仍 RED**。
⇒ **新立 GREEN 的处置次序**：先问「**这段代码能不能干脆不要**」（变异面消除），
再考虑「补一条断言把它钉住」。⚠「变异面已消除」这个档 V5 就有（#261 立的），
但**由一条 GREEN 触发删代码**是第一次。
⚠ **撞出一条与 V8 的 `alive()` 同一族的竞态**：`cancelAllInFlight()` 原先写
`if (active != null && !active.finished) { await(active.exited, …) }`，而 `finishRun` 是**先**置
`finished = true`、**再**写终态、**最后**才落闩 ⇒ 子进程「一发 SIGTERM 就退」时
**整段等待被跳过**、方法在终态落盘之前就返回（表现 `expected "cancelled" but was "queued"`，
且**只在与别的测试类同 JVM 跑时稳定复现**：单独跑 7/7 绿、在被测方法里加一行 `System.out` 也绿
⇒ 典型的「靠竞态才红」）。修法是判据挂**闩**：
`if (active != null && !await(active.exited, KILL_WAIT_MILLIS))`。
⇒ **纪律**：`finished` 的语义是「**已经开始收尾**」，`exited` 才是「**收尾完了**（含落盘）」；
要等**盘上终态**就必须等闩、不能看标志。⚠ `deleteTaskFully` 里的**同款写法照不到**这个竞态
（它传 `deleted=true`，`finalizeRun` 一进来就 `return`）⇒「同样的代码在别处不出事」**不是**判据，
判据是「那一路**有没有终态要落**」。
⚠ **harness 事故第五次**（台账 **#273**，同 #257 ① / #262 ① / #266 / #270 那一族）：
删掉闸门之后**忘了刷新 `/tmp/v8b/backup/`** ⇒ 复跑时 harness 的 `finally` 把**带闸门的旧版**
还原回工作区、两条判定作废、工作区被**静默回退**（靠 `md5sum` + `grep -c cancelRan` 才发现）。
纪律重申：**改完被扫源文件立刻 `cp` 到 `backup/` 并核 md5**；复跑前先 `--preflight`
（锚点计数会当场暴露「文件不是你以为的那一版」）。
⚠ **15 条 RED 逐条都能说出「是哪个断言、为什么这个变异会让它红」**（含 4 条打在**同一个**
根因上的：`R02`「一点都不等」红 **4** 例、`R03`「按删任务的口径取消」红 **6** 例、
`R05`「返回值恒 0」红 **6** 例、`M04`「`stop()` 不取消作业」红 **5** 例）。
⚠ 逐条判定、9 例单测各钉什么、四个夹具的语义见 `03-parity-testing.md` **§3.40**；
⚠ **真机 `kill -TERM` / `kill -9` 仍未验**（沙箱禁绑端口、也不允许真退一个 JVM）
⇒ 步骤写在 `../V9-host-runbook.md` §5 与 `04-integration-guide.md` §8.3，**V9 切换前照跑一次**。

**V8c（Spring 注册路径面：类级 + 方法级 `@RequestMapping` 怎么拼）**：
**4 处 → 4 RED**（累计 **1037 → 1041 处** = **992 RED + 35 ⓒ + 8 ⓓ + 5 消除 + 1 无效变异**，
「跑绿先怀疑夹具」累计**仍 156**——本轮 **0** 条 GREEN）。
⚠ **这一面也不进 golden**：Node 侧**没有对位物**（Node 的分发器由**宿主挂载点**决定谁调它）
⇒ 本批**零语料改动**、三份 golden 的 md5 **逐字未变**，
验收 = `VectorQaControllerMappingTest` 的 **6 例**（**Java-only**、341 行）+ 这 4 处。
⚠ 扫描面只有**一个源文件**（`VectorQaController`），测试面 = `VectorQaControllerMappingTest`
（`ran=14` = 6 新 + 8 既有 `VectorQaControllerTest`）。
⚠ **本批修的是一条真机上才暴露的 bug**（V9 冒烟第①步）：V7 把方法级写成绝对前缀
⇒ 与类级**拼接**成 `/api/vector-qa/api/vector-qa/**` ⇒ **19 个端点全部 404**。
四处变异逐条：`M01` 改回 V7 的写法（**6 红**，其中一条现场就是「`GET /api/vector-qa/env`
拿到 NO-HANDLER」）/ `M02` 只留 `{"/**"}`（**1 红** ⇒ 顺带钉出 `PathPatternParser` 的 `/**`
**也**匹配裸前缀，`""` 是**显式**钉）/ `M03` 降级成 `/*`（**3 红**，深路径派不到）/
`M04` 删类级（**2 红**，`/**` 变成全站兼底、把 `/api/org-graph/assets` 也吃了）。
⚠ **关键佐证**：`M01` 跑时既有的 `VectorQaControllerTest` **8 例全绿**
⇒ **逃逸路径当场坐实**：L 段 182 例与那 8 例驱动的都是**直接构造**的
`VectorQaHttpRequest`，绕开了 Spring 的注册与派发。
⇒ **新立纪律「注册面也是被测面」**：注解拼出来的路径必须有测试钉住
（与 #271 的「测试面纪律」同族：那族讲**断言要挂在出口**，这条讲**入口本身就是一段配置**）。
⚠ 顺带实测出一条**已知分歧**（台账 **#277**、§12 的 **R10**）：带 `Origin` +
`Access-Control-Request-Method` 的**浏览器真预检**被 `AbstractHandlerMapping` 换成
`PreFlightHandler`、并由插在**第 0 位**的 CORS 拦截器答 **403 `Invalid CORS request`**
（`PreFlightHandler.handleRequest` 本体是**空方法**，`javap` 实测 `Code: 0: return`）
⇒ **到不了** `dispatch`；Node 对同一发是 **204 + 三条 CORS 头**。
**同源部署不受影响**、`curl -X OPTIONS`（不带 `Origin`）也不受影响 ⇒ 手册 §6 的冒烟第②步照过。
⚠ 逐条判定、6 例单测各钉什么见 `03-parity-testing.md` **§3.41**；
⚠ **真机复验仍未做**（沙箱禁绑端口）⇒ 重新 `mvn -B -o -DskipTests package` 出 fat jar，
照 `../V9-host-runbook.md` §6 跑第①步（`GET /api/vector-qa/env` 应是 **200**）。

**V8d（Servlet 派发面：`OPTIONS` 到底谁答、在哪一层答）**：
**8 处 → 8 RED**（累计 **1041 → 1049 处** = **1000 RED + 35 ⓒ + 8 ⓓ + 5 消除 + 1 无效变异**，
「跑绿先怀疑夹具」累计**仍 156**——本轮 **0** 条 GREEN）。
⚠ **这一面同样不进 golden**：那三条 CORS 头**本来就在语料里**（L 段的 `OPTIONS` 例逐字比过），
但「**谁在什么位置答这一发**」Node 侧没有对位物（Node 的分发器直接挂在 `server.js` 的 `req` 上、天生第一手）
⇒ 本批**零语料改动**、三份 golden 的 md5 **逐字未变**（**连续第四个**），
验收 = `VectorQaOptionsFilterTest` 的 **9 例**（**Java-only**、310 行）+ 这 8 处。
⚠ 扫描面是**四个源文件**（`VectorQaOptionsFilter` / `VectorQaController` / `VectorQaRouter` /
`GraphBuilderServerConfiguration`），测试面 = `VectorQaOptionsFilterTest,VectorQaControllerMappingTest,`
`VectorQaControllerTest,ServerConfigurationWiringTest`（`ran=31`）；跑了两轮，第二轮对**最终**源码。
⚠ **本批修的是宿主机复验 V8c 时撞出的第二条真 bug**（冒烟第②步）：`OPTIONS /api/vector-qa/tasks`
拿到 **200 + `Allow`**（Spring 的 `HttpOptionsHandler` 截胡、`dispatch` 不跑），契约要 **204 + 正好三条头**；
带 `Origin` 的真预检是 **403**（#277）⇒ 修法见 §4.2 的 `VectorQaOptionsFilter` 那一行。
八处变异逐条：`M01` `shouldNotFilter` 恒 `false`（**1 红**：`otherMethodsPassThroughUntouched`）/
`M02` 去掉「必须是 `OPTIONS`」那一半（**1 红**：同一条 ⇒ 两半把关各有一颗钉子）/
`M03` 命中后永远交回 chain（**4 红**）/ `M04` 改 router 里那条头的值（**3 红，且三个测试类都红**
⇒ **坐实「委托而不是抄一份」**）/ `M05` `body` 不再恒 `null`（**1 红**）/
`M06` 去掉 `@ConditionalOnMissingBean`（**1 红**）/ `M07` `underPrefix` 放宽成 `startsWith(PREFIX)`
（**1 红**，⚠ **只有直断那颗钉子红**、循环那层照不到 ⇒ 「同一条性质要挂两个观测点」）/
`M08` 去掉裸前缀那一支（**3 红**）。
⇒ **新立纪律「注册面对了 ≠ Servlet 派发面对了」**：`@RequestMapping` 只决定「Spring 会不会把这一发
交给你的方法」，而框架自己还有一层默认应答（`OPTIONS` / CORS / `Allow`）会抢在 handler 前面；
钉派发面必须**真起 `DispatcherServlet`**（`VectorQaOptionsFilterTest` 有两例就是这么搭的），
只起 `RequestMappingHandlerMapping`（V8c 那个夹具）照不到。
⚠ 顺带**修掉 V8c 留下的一条假保险**：`optionsResolvesToDispatchUnderTheSinglePrefix` 原先只断
`isInstanceOf(HandlerMethod.class)`，而 `HttpOptionsHandler` **也**被包成 `HandlerMethod`
⇒ 现在改成先断 `getBeanType().getSimpleName()` == `"HttpOptionsHandler"`；
`crossOriginPreflightNeverReachesDispatch` 的定位也从「钉已知分歧」改成
「钉 Spring 那一层的原始行为 = Filter 被摘掉 / 被覆盖时的**报警器**」。
⚠ 逐条判定、9 例单测各钉什么见 `03-parity-testing.md` **§3.42**；
⚠ **真机复验仍未做**（沙箱禁绑端口）⇒ 重新 `mvn -B -o -DskipTests package` 出 fat jar，
照 `../V9-host-runbook.md` §6 跑第②步（`OPTIONS /api/vector-qa/tasks` 应是 **204 + 三条头**、
**没有** `Allow` / `Accept-Patch`；带 `Origin` 的真预检也是 **204**）。
（✅ **宿主机已复验通过**：`OPTIONS` 两发都是 204 + 三条头、逐字对上；冒烟 ①–⑨ 与 §5 关停面也全过，
只剩 V8e 那两条新偏差。）

**V8e（wire 面：`Content-Type` 怎么上线路 + 关停日志面：`System.Logger` 在关停时刻会丢）**：
**12 处 → 12 RED**（累计 **1049 → 1061 处** = **1012 RED + 35 ⓒ + 8 ⓓ + 5 消除 + 1 无效变异**，
「跑绿先怀疑夹具」累计**仍 156**——本轮 **0** 条 GREEN）。
⚠ **这两面同样不进 golden**：`Content-Type` 的字面量与那行中文日志文案**本来就在语料里**
（K 段的 CSV 头、`sideEffects.logs` 的关停行都逐字比过），但「**谁在哪一层把它写出去**」
「**关停时刻哪个日志门面还活着**」Node 侧没有对位物（Node 的 `res.writeHead` 天生第一手、
`console.log` 天生直达 stdout）⇒ 本批**零语料改动**、三份 golden 的 md5 **逐字未变**（**连续第五个**），
验收 = `ContentTypeWriterTest` 的 **9 例** + `VectorQaLogSinkTest` 的 **4 例**（都 **Java-only**）+ 这 12 处。
⚠ 扫描面是**五个源文件**（`ContentTypeWriter` / `VectorQaController` / `AuditStreamController` /
`VectorQaLogSink` / `VectorQaMaintenance`），测试面 = `ContentTypeWriterTest,VectorQaLogSinkTest,`
`VectorQaControllerTest,AuditStreamControllerTest,VectorQaMaintenanceTest,ServerConfigurationWiringTest`
（`ran=44`）；⚠ **本轮只跑了一轮带 `-Dtest` 的子集**——12 条**全部 RED**，而「子集 RED ⇒ 全量必 RED」
（全量是子集的超集），所以不必再花 12 分钟跑 `--full`；全量 `mvn -B -o test` 在收尾时对**还原后的最终源码**跑过一遍（**2005 例全绿**）。
**Bug A 那 9 处**逐条：`M01` 去掉「字面量 == `getContentType()` 就短路」（**1 红**：
`jsonEnvelopeIsUnchangedByTheWriter`「短路那条路不碰 `contentInfo`」）/
`M02` 去掉 `setContentType(null)`（**4 红** ⇒ **坐实「不清 `contentInfo` 就会被 `prepareResponse` 盖回去」**）/
`M03` `mimeHeadersOf` 恒 `null`（**5 红**）/ `M04` `write` 退回「所有头一律 `setHeader`」（**1 红**：
`csvDownloadPinsTheWireLiteral`）/ `M05` SSE 退回 `setHeader`（**1 红**：`sseHeaderPinsTheWireLiteral`
⇒ 同族第三处也有钉子）/ `M09` 去掉标准路径那一发 `setHeader`（**5 红，两个测试类都红**
⇒ **坐实「降级也绝不能丢头」**）/ `M10` `unwrap` 不剥壳（**3 红**）/ `M11` 去掉 `ResponseFacade#response`
的字段回退（**5 红**，真机上 Spring 交进来的**正是门面**）/ `M12` 反射不 `setAccessible`（**5 红**，
`response` 是 `protected`、跨包）。
**Bug B 那 3 处**：`M06` `SYSTEM` 改回 `System.Logger`（**3 红**：运行期那条 + 关停时刻那条 +
逐字透传那条；`stackTraceOf` 那条与日志框架无关、照绿 ⇒ **红得有分寸**）/
`M07` logger 名换成另一个字面量（**1 红**：⚠ **只有 `getLoggerName()` 那颗会红**——logback 的
**父 logger 追加性**让 `…vectorqa.renamed` 的事件照样冒到 `…vectorqa` 的 appender 上；
⚠ 这条**第一版写成 `VectorQaLogSink.class.getName()`**，接口内自引用触发**类初始化失败**
⇒ 6 红 7 错、`NoClassDefFoundError`，**红的理由不对**，已换成「另一个字面量」重跑）/
`M08` 改写那行关停日志的文案（**6 红**：`VectorQaMaintenanceTest` 六个观测点都盯着它
⇒ 手册 §5.1 那句验收判据是**逐字**契约）。
⇒ **新立纪律两条**：① **wire 面 ≠ 容器 API 面**——容器会把 `Content-Type` **重新序列化**，
而 `MockHttpServletResponse` **不归一化** ⇒ 既有测试「看起来一直是对的」（钉 wire 必须搭一层
**真容器对象**，`ContentTypeWriterTest` 就是不绑端口搭的真 connector `Response` + `ResponseFacade`）；
② **关停路径上别用 `System.Logger`**——JDK 内建的 `LoggerFinder` 把它接到 JUL 上，
而 `LogManager$Cleaner` 会在关停时刻把 JUL 的 handler 全 `reset()` 掉。
⚠ 逐条判定、13 例单测各钉什么见 `03-parity-testing.md` **§3.43 / §3.44**、台账 **#281–#283**；
⚠ **真机复验仍未做**（沙箱禁绑端口）⇒ 重新 `mvn -B -o -DskipTests package` 出 fat jar，
照 `../V9-host-runbook.md` §6 跑第 ⑦⑧ 步（CSV 下载的 `Content-Type` **分号后必须有那一个空格**）
与 §5.1（SIGTERM 后 stdout 要出现「`[vector-qa] 关停：已取消在跑/排队作业 N 个`」那一行）。
（✅ **宿主机已复验通过**：`package` 成功 **183 类 / 2005 例**、jar **45 MB**；CSV 与 matrix 的 wire 头
都是 `text/csv; charset=utf-8`（**分号后有空格**）、BOM 一次 / CRLF / RFC 5987 回归无损、
JSON 壳与 `OPTIONS` 的 204 + 三条头不受影响；§5.1 那行关停日志**已落盘**。
⚠ 只剩**第五条**：那行日志打了**两行** ⇒ 由 **V8f** 修掉，见下面这一段。）

**V8f（关停双路径的并发面：hook 与 `destroyMethod` 谁答、答几次）**：
**6 处 → 5 RED + 1 ⓒ**（累计 **1061 → 1067 处** = **1017 RED + 36 ⓒ + 8 ⓓ + 5 消除 + 1 无效变异**，
「跑绿先怀疑夹具」累计 **156 → 158**——本轮 **2** 条 GREEN，判据见下）。
⚠ **这一面不进 golden**：Node 侧**根本没有「两条关停路径」**这回事（`startVectorQaMaintenance()`
只有一个 `pruneTimer`，fork 子进程靠 `process.on('disconnect')` 自己退）⇒ `cancelAllInFlight()`
**零 golden 覆盖**，本批**零语料改动**、三份 golden 的 md5 **逐字未变**（**连续第六个**），
验收 = `VectorQaMaintenanceTest` 的 **11 例**（**9 → 11**，**零新增测试类**）+ 这 6 处。
⚠ 扫描面是**两个源文件**（`VectorQaJobRegistry` / `VectorQaMaintenance`），测试面 =
`VectorQaMaintenanceTest`（`ran=11`）；⚠ **本轮同样只跑了一轮带 `-Dtest` 的子集**
（子集 RED ⇒ 全量必 RED，全量是超集）；全量 `mvn -B -o test` 在收尾时对**还原后的最终源码**
跑过一遍（**2007 例全绿**、`01:14`）。
逐条：`M01` 去掉 **embed** 侧的认领互斥（**1 红**：`racingPathsClaimAnInFlightEmbeddingJobOnlyOnce:241`）/
`M01b` 去掉 **run** 侧的认领互斥（**1 红**：`hookAndDestroyPathRacingCancelOnlyOnce:300`
⇒ **这就是真机那个 bug 的原样**）/ `M02`「不等认领、一律等活跃运行」（**1 红**：`:300`
⇒ 钉住「没认领到的那一路**连等都不等**」= 墙钟不翻倍的那一半）/ `M03` 去掉 `cancelled > 0`
的判定（**4 红**：`:241` / `:263` / `:303` / `:332` ⇒ 「没作业就一声不响」与「只打一行」
是同一个判定的两面）/ `M05`「认领到了也不等 `exited` 闩」（**5 红**：`:142` / `:160` / `:264` /
`:300` / `:323` ⇒ **V8b 那条「判据挂闩不挂标志」的纪律仍在守着**）/ `M04` 去掉 `releaseClaims`
的回滚（**GREEN ⇒ 记 1 条新 ⓒ**）。
⚠ **两条 GREEN 的判据（第三条判据纪律的又一次兑现）**：① `M01` **第一版也是 GREEN**——
那时只有 run 侧那颗钉子 ⇒ 「**GREEN 先怀疑测试面选窄了**」，补上 embed 那颗（第二个观测点）才转红，
与 V8d 的 `M07`、V8 的 `V8-G03` 同一形状：「**一个行为要两个观测点**」；
② `M04` 是**真无观测点**——要让 `cancelTaskWork` 半途抛 `RuntimeException` 就得往 store 做
**故障注入**，而沙箱是 **root**、`chmod` 那套失效 ⇒ 没有不引入新接缝的钉法；
⚠ 它**不是等价变异**：真机上 store 写失败时，回滚就是「另一路还能收」的那一重保险。
⇒ **新立纪律一条**：**并发面也是被测面**——双路径 / 多线程的**互斥**不能用**顺序**调用钉
（旧那颗 `hookAndDestroyPathDoNotCancelTwice` 钉的正是顺序交错，`1992 例全绿` 照不到真机）；
钉法 = `CyclicBarrier` 同毫秒放闸 + 让状态**挂住**（`launcher.ignoreSigterm = true` 让 `runActive`
不被 waiter 清掉）做**确定性**复现，断言用 `containsExactly`（**不是** `contains`）。
⚠ 逐条判定、两颗新钉各钉什么见 `03-parity-testing.md` **§3.45**、台账 **#284**；
⚠ **真机复验仍未做**（沙箱禁绑端口、也发不了真 SIGTERM 给 fat jar）⇒ 重新
`mvn -B -o -DskipTests package` 出 fat jar，照 `../V9-host-runbook.md` **§5.1** 发一发 SIGTERM：
那行日志 `grep -c` 应为 **1**（V8f 之前是同一毫秒的 **2**），且**关停墙钟不再翻倍**。

**V8g（取消对 `pumpRuns()` 的原子性：认领与取消必须在同一次持锁里）**：
**4 处 → 3 RED + 1 ⓒ**（累计 **1067 → 1071 处** = **1020 RED + 37 ⓒ + 8 ⓓ + 5 消除 + 1 无效变异**，
「跑绿先怀疑夹具」累计 **158 → 159**——本轮 **1** 条 GREEN，判据见下）。
⚠ **这一批不在原计划里，也不是用户报的**：是跑 **V8f 收尾门禁**时撞出来的**一次间歇性失败**
——`-Dtest=VectorQaMaintenanceTest` 的 11 例挂 1 例（`stopCancelsQueuedRunsAtOnceAndNeverLaunchesThem`
报 `expected: "cancelled" but was: "queued"`、整例 **10.04 s**）。三条自证 ⇒ 判定为
**一直存在的竞态**、**不许靠复跑洗绿**：① 单跑那 1 例 **0.379 s 全绿**；② 整类连跑 **10 次全绿**
（≈1/11 间歇）；③ 三份源码与 V8f 收尾**逐字节相同**（md5 / mtime 都对得上 ⇒ 不是「改坏了」）。
根因：V8f 把「**认领**」放进 `lock`、「按 `taskId` **逐个取消**」留在**锁外** ⇒ 取消**活跃**那条
会让 waiter 走 `finishRun` 清掉 `runActive`，紧接着 **`pumpRuns()`** 把**排队**那条提起来
**真启动一个子进程**；此时第二轮 `cancelTaskWork` 若恰好在 `job.child` 还没赋值那一刻看到它，
就会**只置 `cancelled`、一发 `terminate()` 都发不出去**。三个后果与实测逐字对上：
① 关停期间**白起一个子进程**（真机上是孤儿，靠 worker 的父 PID 看门狗 ≤3 s 自退）
② 盘上停在 **`queued`**（要等下次 `StartupReconciler` 收敛成 `interrupted`）
③ 测试侧 `awaitIdle` **空转满 10 s** 后失败。
修法：**认领 + 取消并进同一次 `synchronized (lock)`**（`lock` 可重入、段内无任何等闩动作）；
⚠ **`await(active.exited, KILL_WAIT_MILLIS)` 与升级 SIGKILL 刻意留在锁外**——挪进去就是**自锁**；
⚠ `cancelTaskWork` **一行未动**（golden 对拍面 `routes/vector-qa.js:552`）⇒ `VectorQaJobRegistry`
**1265 → 1280**、主代码 **+15 行**、**零新类 / 零新 `@Bean` / 零新依赖 / 零改 `pom.xml`**。
⚠ **这一面不进 golden**：**Node 侧没有对位物**（单线程 ⇒ 那个取消循环**天生原子**，
压根没有「waiter 清掉活跃位后队列自己往前走」这回事）⇒ **零 golden 覆盖、零语料改动**
（**连续第七个**）、三份 golden 的 md5 **逐字未变**；验收 = `VectorQaMaintenanceTest` 的
**12 例**（**11 → 12**，**零新增测试类**）+ 这 4 处。
新钉 `cancellingTheActiveRunMustNotPumpTheQueuedOne`：给 `RecordingLauncher` 加一个
**`signalDelayMillis` 旋钮**（发完信号**卡在调用方线程里 400 ms**）⇒ 把原本只有几微秒的窗口
**放大成必然命中**（修前**确定性 RED**：`launches` 里真的多出排队那条 runId；修后**确定性 GREEN**）。
逐条：`G01` 把取消循环挪回**锁外**（**1 红**：`:206` ⇒ 这就是本批修掉的那个竞态的原样）/
`G02` 把 `await(active.exited, …)` **塞进锁里**（**5 红**：`:207` / `:291` / `:127` / `:351` / `:140`，
整类 **81.32 s** ⇒ 钉住「等闩必须在锁外」= **别自锁**）/
`G03` 去掉 **run** 侧的认领互斥（= V8f 的 `M01b`，**1 红**：`:329`
⇒ **证明这次重构没把 V8f 那颗钉子弄松**）/ `G04` 去掉 `releaseClaims` 的回滚
（**GREEN ⇒ 记 1 条 ⓒ**，与 V8f 的 `M04` 是**同一个面**：沙箱是 **root**、`chmod` 失效，
无法对 store 做故障注入 ⇒ 无观测点；⚠ 它**不是等价变异**）。
⚠ 扫描面是**一个源文件**（`VectorQaJobRegistry`），测试面 = `VectorQaMaintenanceTest`（`ran=12`）；
⚠ **本轮同样只跑了一轮带 `-Dtest` 的子集**（子集 RED ⇒ 全量必 RED，全量是超集）；
全量 `mvn -B -o test` 在收尾时对**还原后的最终源码**跑过一遍（**2008 例全绿**、`01:16`）。
⇒ **新立纪律一条**：**间歇性失败一律当缺陷查到底、不许靠复跑洗绿**；钉法 = 给假协作者加
**延时旋钮**（`signalDelayMillis`）把微秒级窗口放大成**必然命中**
（台账 **#286**、`03-parity-testing.md` **§3.46**）。
⚠ 真机复验**不需要新步骤**（这一面沙箱内已确定性钉住）⇒ 重打包后照
`../V9-host-runbook.md` **§5.1** 复验 V8f 那行日志即可（`grep -c` 应为 **1**）；
要**专门**验 V8g 就起**两条**运行（一活跃一排队）再 SIGTERM ⇒ 盘上**两条都 `cancelled`**、
`pgrep -af VectorQaWorkerMain` 全程**只应看到一个**子进程。
⚠ **遗留**：关停**期间新排进来**的作业仍可能被 `pumpRuns()` 启动（`cancelAllInFlight()`
返回**之后**入队的那一条）——与 V8f 记的「同一个 `taskId` 在两路之间又排进一个新作业」
同族窄口，属既有行为、未修。

**V8h（关停日志与 logging 系统 teardown 的发生顺序：后到那一路必须 join 先到那一路的完整一轮）**：
**新增 5 处 → 3 RED + 1 ⓒ + 1 ⓓ**（累计 **1071 → 1078 处** = **1023 RED + 38 ⓒ + 9 ⓓ + 7 消除 + 1 无效变异**，
「跑绿先怀疑夹具」累计 **159 → 164**——本轮 **5** 条 GREEN，判据见下）。
⚠ **这一批也不在原计划里**：是用户在**宿主机复验 V8f/V8g** 时撞出来的**第六条真机偏差**——
**行为面全部正确**（在作业真 `running` 时发 `SIGTERM`：父进程 **12 s** 内退出、盘上落
`cancelled` + `已取消` + 无 `pid` 键、**零孤儿**子进程、重启 reconcile 正常），但手册 §5.1 那行
「`[vector-qa] 关停：已取消在跑/排队作业 1 个」从 stdout 里**彻底消失**（`grep -c` = **0**），
而且**整个关停阶段无任何日志输出**。用户的两条猜测（「逐 job 认领改造后**日志路径没走到**」/
「logback 在 JVM 退出时**没 flush**」）⚠ **两条都被实证否证**。
根因：`logging.register-shutdown-hook` 缺省 **true** ⇒ `LogbackLoggingSystem.getShutdownHandler()`
（字节码就是 **`LoggerContext.stop()`**）被挂进 Spring 自己的 `SpringApplicationShutdownHook`，
而那个 hook 是**三步顺序**的：① `contexts.forEach(this::closeAndWait)`（**同步**关上下文，
`destroyMethod` 就在这里面，之后按 `TIMEOUT = 10 min` 轮询）→ ② … → ③ **停日志系统**。
V8f 的逐 job 认领让 hook 那一路（**没有**关上下文的开销、天生有 head start）**几乎总是先抢到**
⇒ `stop()` 那一轮数到 `0`、**毫秒级返回** ⇒ `context.close()` 立刻走完 ⇒ logback 在 t+ε 就被停
⇒ hook 那一路在 **t+5 s**（真机 t+10 s）才写的那行**落进死 appender**。
⚠ **`V8e` 时为什么看得见**（那时是**两行**）：两路各跑完整一轮 ⇒ `stop()` 把 `context.close()`
**阻塞了 ~10 s** ⇒ logback 一直活着。**`V8f` 修掉「两行」的同时，无意中也拆掉了
「挡住 logback teardown」这个副作用** ⇒ 变成 0 行（而 `0 行` 比 `2 行` **更难发现**：行为面全对）。
修法：把那个**副作用升格成显式契约**——`VectorQaMaintenance` 里加一个「**关停轮次闩**」（`roundLock` + `roundLatch`）：
**后到的那一路必须 join 先到那一路的完整一轮（含日志语句本身）才返回**。
`enterRound()` **先换闩再 await**、`exitRound()` 的 `countDown` **刻意放在日志之后**、
join **有上界** `ROUND_JOIN_MILLIS = KILL_WAIT_MILLIS * 2 + 1000` ≈ **11 s**（= 一轮关停的最坏耗时）、
join 之后**仍然跑自己那一遍**。⚠ **无死锁**：`stop()` 持 `this` 监视器，但 hook 体走的
`cancelInFlight()` **刻意不 `synchronized`** ⇒ 后到那一路等的是 `roundLatch`（不需 `this`）；`roundLock` 段内**绝不 await**。
⚠ **墙钟仍是一轮**（join 的是**同一轮**、不是再来一轮）⇒ V8f 压回来的「不翻倍」没丢。
⚠ `VectorQaJobRegistry` **一行未改**（md5 仍 `e5edf72c…`、`grep -c shutdownClaimed` 仍 **8**）⇒
V8g 划好的锁边界与 `G01`/`G02` 全保持；`cancelTaskWork` 仍一行未动（golden 对拍面）。
⚠ **别去改 `logging.register-shutdown-hook` 来「修」这一条**：那只是掊症状掩盖（且宿主自己的配置未必跟着改）。
⚠ **这一面不进 golden**：Node 侧**没有对位物**（单线程 + `console.log` **天生直达 stdout**，
既没有「两条关停路径」，也没有「logging 系统会被框架停掉」这回事）⇒ **零 golden 覆盖、零语料改动**
（**连续第八个**）、三份 golden 的 md5 **逐字未变**；验收 = `VectorQaMaintenanceTest` 的
**13 例**（**12 → 13**，**零新增测试类**）+ 这 5 处。
新钉 `theLatePathMustNotReturnBeforeTheShutdownLogLineIsWritten`：给 `CollectingLogs` 加**两个旋钮**——
`enteredShutdownLine`（一进 `info()` 且文案含「关停」就 `countDown`，让主线程**确定性地**知道
「另一路已经进到那行日志里」）与 `logDelayMillis = 400`（把「进了 `info()` 但还没写完」放大成
**必然命中**；真机上它就是「等满 `KILL_WAIT` 才写」的那 5–10 s），然后断
**`stop()` 返回的那一刻**那行已在盘上。⚠ 断言必须是这个**顺序**性质：
只断「最终有那一行」的话，**没有 join 也一样绿**（hook 线程迟早写完）⇒ 照不到本 bug。
修前**确定性 RED**（`stop()` **0.023 s** 就返回了）、修后**确定性 GREEN**。
逐条：`H01` 后到那一路**不 join**（**1 红**：`:371` ⇒ 修复本身的钉子）/
`H02` `countDown` 挪到**日志之前**（**1 红**：同一条 `:371` ⇒ 钉住「闩必须代表**日志写完**」）/
`H03` 把 join 换成**一次性闸门**（**1 红**：`startAfterStopReinstallsHookAndReArmsCancel:393`
⇒ 钉住「join 之后**仍跑自己那一遍**」，也就是 V8f 刻意拒绝闸门的那条理由）/
`H04` 去掉 join 的**上界**（**GREEN ⇒ 记 1 条新 ⓒ**：在全部「一轮 ≤ 11 s」的可达输入上与原码恒等；
能区分两者的唯一输入是「一轮 > 11 s」，而那种输入下原码是**刻意**放弃等待的（宁可丢一行日志，
也不让一条挂死的关停路径把 JVM 钉住），变异体反而更「对」⇒ **不构成断言面**；上界是**安全阀**）/
`H05` `enterRound` 改成**先 await 再换闩**（**GREEN ⇒ 记 1 条新 ⓓ**，第 **9** 条：
两者只在「**第三条**关停路径恰好在那个窗口里进来」时才有差别，而生产上关停路径**只有两条**
（JVM hook 与 `destroyMethod`）⇒ 那条分支**不可达**；仍按「先挂牌再 await」写是为宿主自己再调一次
`stop()` 的场景兑底，属**防御性**代码）。
⚠ **另重跑前批 7 处**（证明本轮重构没弄松前两批的钉）：`H06`（= V8f 的 `M01`，embed 侧认领）
**1 红** / `G01`（取消循环挪回锁外）**1 红** / `M03r`（去掉 `cancelled > 0`）**5 红**（比 V8f 的 4 红**多一颗** = 新钉）/
`M05r`（认领到了也不等 `exited` 闩）**6 红**（比 V8f 的 5 红**多一颗**）/ `G02r`（等闩塞进锁里 = 自锁）
**6 红**、整类 **91.73 s**（V8g 实测 81.32 s，多出来的正是新钉那一轮）。
⚠⚠ **但 `G03`（run 侧认领互斥）与 `M02`（不等认领、一律等活跃运行）由 RED 转 GREEN**
⇒ 按「跑绿先怀疑夹具」查到底：**join 把两轮完全串行化了**——后到那一路的 `cancelAllInFlight()`
是在先到那一路**连日志都打完之后**才开始的，而先到那一路**不等到活跃子进程退出就不返回**，
子进程一退 waiter 就清掉 `runActive` ⇒ 第二轮进来时 `cancelTaskWork` 那一段**根本命中不了**
（它对活跃运行**不查**是否已取消过，所以「命中不了」的唯一原因就是**活跃位已清**），
而子进程也**早已退出** ⇒ `await(exited)` 立刻返回 true、既不多等也不多杀 ⇒ 两个变异体**没有可观测差别**。
⚠ 结论**不是**「run 侧认领变成死代码了」，而是「**它的观测点被 join 吃掉了**」：认领仍**承重**，
但只在两种病态输入下才可见——① join **超界**（一轮 > 11 s）⇒ 两轮重新重叠；
② 子进程**连 `SIGKILL` 都不理**（例如卡在 D 状态）⇒ 第一轮返回时作业**仍在册**、第二轮照样看得见它。
钉这两种输入都要花一轮 **2 × `KILL_WAIT` = 10 s** 且与 **11 s** 上界只差 **1 s** ⇒ 会引入**间歇性**
（V8g 立的硬纪律**不允许**）⇒ **刻意不加**，改为登记「**变异面已消除**」（**5 → 7**）并写进遗留；
⚠ 同时 **embed 侧的认领仍确定性 RED**（`H06`：embed 作业阻塞在端口调用里、两轮之间**必然仍在册**）
⇒ 「逐 job 认领」这个机制**整体仍在被看守**，只是 run 那一侧的观测点消失了；
这也正好兑现了 V8f 立的「**一个行为要两个观测点**」——现在 run 侧那个被上游的串行化拿走了，只剩 embed 侧这一个。
⚠ **探针铁证**（沙箱内**真 JVM + 真 `SIGTERM`**、不绑端口；`/tmp/v8h/`）：修前 `r1` 的 stdout
`grep -c` = **0**、而旁路 trace 里 `logSink.info CALLED` **明明发生了**（且 `cancelled == 1`）、
trace 里**完全没有** `[ionShutdownHook]` 的 `logSink` 调用；修后 `r2`/`r3`/`r4` = **1 / 1 / 1**，
墙钟 **5.0244 / 5.0239 / 5.0232 s**（修前 **5.0217 s** ⇒ **没翻倍**），stdout 那行的时间戳与 trace 里
`logSink.info RETURNED` **逐毫秒对上**、logger 名仍是 `com.graphbuilder.server.vectorqa`。
⚠ 扫描面是**两个源文件**（`VectorQaMaintenance` / `VectorQaJobRegistry`），测试面 = `VectorQaMaintenanceTest`（`ran=13`）；
⚠ **本轮同样只跑了一轮带 `-Dtest` 的子集**（子集 RED ⇒ 全量必 RED）；
全量 `mvn -B -o test` 在收尾时对**还原后的最终源码**跑过一遍（**2009 例全绿**、`01:06`）。
⇒ **新立纪律两条**：① **「日志能不能落盘」是发生顺序问题、不是门面选择问题**——
V8e 把出口从 `System.Logger` 换到 SLF4J 只保证了「**有人接**」，**不**保证「**接的时候还活着**」；
凡是**在关停路径上与框架并发写日志**的代码，都必须有一个**顺序闩**把自己挡在 logging teardown 之前。
② **给一个重复副作用去重时，要先查它是不是顺带承担着另一个隐性职责**——V8f 把「两行」修成「一行」时，
顺手拆掉了「`stop()` 阻塞 `context.close()` ⇒ logback 还活着」这个**没人写下来的契约**，
于是修好一个偏差、开出另一个（台账 **#288**、`03-parity-testing.md` **§3.47**）。
⚠ 真机复验**不需要新步骤**：重打包后照 `../V9-host-runbook.md` **§5.1** 发一发 `SIGTERM` ⇒
那行 `grep -c` 应为 **1**（V8f 之前是 **2**、V8f–V8g 是 **0**），行为面判据**不变**。
⚠ **遗留**：① join 的上界是 **11 s**，若某轮真超界（例如待取消的任务多到写盘就花掉 11 s），
`stop()` 会先行返回、logback 可能又抢在前面 ⇒ 那行**仍可能丢**（属刻意取舍）；
② 宿主若**覆盖** `vectorQaMaintenance` Bean（把清理交给平台定时任务），join 语义随之消失
⇒ 平台必须自己保证「关停日志在 logging 系统 teardown 之前写完」；
③ `ROUND_JOIN_MILLIS` 这个上界**本身没有钉**（钉它要跑一颗 >11 s 的用例并在套件里留一条永久阻塞的线程）。

### 7.3 验收线

- `mvn -B test` 全绿：预计 **1606 → ≈1835 例**、**164 → ≈186 类**
  ⇒ **✅ V7/V8/V8b/V8c/V8d/V8e/V8f/V8g/V8h 之后实测 2009 例 / 183 类，双双超出原估上沿**
  （V1a + V1b + V2a + V2b + V3a + V3b-1 + V3b-2 + V3b-3 + V3b-4 + V3b-5 + V4 + V5 + V6 + **V7 + V8 + V8b + V8c + V8d + V8e + V8f + V8g + V8h**
  已落地 **2009 例 / 183 类**：core **133** 类 / **1399** 例 + server **50** 类 / **610** 例
  （⚠ **V7** 是 1398 + 563 = **1961**，**V8** 又净增 **7 例**补断言、测试类数不变 = **1968 / 178**，
  **V8b** 再净增 **1 个测试类 / 9 例**（`VectorQaMaintenanceTest`，Java-only）= **1977 / 179**，
  **V8c** 再净增 **1 个测试类 / 6 例**（`VectorQaControllerMappingTest`，Java-only）= **1983 / 180**，
  **V8d** 再净增 **1 个测试类 / 9 例**（`VectorQaOptionsFilterTest`，Java-only）= **1992 / 181**，
  **V8e** 再净增 **2 个测试类 / 13 例**（`ContentTypeWriterTest` **9** + `VectorQaLogSinkTest` **4**，Java-only）= **2005 / 183**，
  **V8f** 再净增 **0 个测试类 / 2 例**（给 `VectorQaMaintenanceTest` 补两颗**并发交错**钉，**9 → 11**，Java-only）= **2007 / 183**，
  **V8g** 再净增 **0 个测试类 / 1 例**（给同一个类补一颗**取消原子性**钉，**11 → 12**，Java-only）= **2008 / 183**，
  **V8h** 再净增 **0 个测试类 / 1 例**（给同一个类补一颗**关停日志的发生顺序**钉，**12 → 13**，Java-only）= **2009 / 183**）；
  **V7 净增 12 个主类 + 3 个测试类 / 205 例**：core `VectorQaDetailRowsTest` **8** 例，
  server `VectorQaRoutesEndpointTest` **186** 例（182 例脚本回放 + 4 道守卫；`@AfterAll` 通过时不计数）
  + `VectorQaControllerTest` **7** 例（新文件，Servlet 皮此前**零覆盖**）
  + `VectorQaWorkerLauncherTest` 8 → **10** 例 + `ServerConfigurationWiringTest` 3 → **5** 例；
  V6 那一轮是 **1756 例 / 175 类**：core **132** 类 / **1390** 例 + server **43** 类 / **366** 例；
  V3b-3 净增 **1 个测试类 / 19 例**、
  V3b-4 净增 **1 个测试类 / 20 例**、V3b-5 净增 **1 个测试类 / 21 例**、
  V4 净增 **1 个主类 + 1 个测试类 / 27 例**、V5 净增 **4 个主类 + 1 个测试类 / 6 例**（全部在 core）、
  **V6 净增 5 个主类 + 2 个测试类 / 18 例**（⚠ **第一次两个模块同时增类**：core
  `VectorQaWorkerTest` **10 例** + server `VectorQaWorkerLauncherTest` **8 例**）。
  ⚠ **V4 与 V5 的「1738 例」是同数不同构**，收尾时**必须写清**，否则下一批会以为总数没动：
  V4 那 1738 = core 1374 + server **364**（其中 `server.parity.NodeParityTest` 贡献 **6** 例），
  V5 这 1738 = core **1380**（+`VectorQaEmbedTest` 的 6 例）+ server **358**
  （`NodeParityTest` 贡献 **0** 例）。**V6 是 1756** = core **1390**（+`VectorQaWorkerTest` 的 10 例）
  + server **366**（+`VectorQaWorkerLauncherTest` 的 8 例，`NodeParityTest` 仍贡献 **0** 例）。
  ⚠ `NodeParityTest` 贡献 0 例的原因是它 `@BeforeAll` 里那道
  `Assumptions.assumeTrue(resolveDataDir() != null)` 现在**恒假**——它找的是**工作区外**的
  `/lqh/code/graph-builder/data`（那个目录已不存在），⇒ 整类 `Tests run: 0` **自跳过**
  （`Skipped` 计数仍是 0，因为 JUnit 5 把「容器级 assumption 失败」记成**没跑**而不是**跳过**）。
  ⚠ 因此 **`mvn -B -o test` 现在不需要 `-Dgraphbuilder.parity.dataDir` override 了**
  （上一轮那条遗留已自愈）；代价是**那 6 例读真实 `data/` 的对拍暂时不在门禁里**，
  与 `verify-goldens.sh` 的「跳过 **4**」同属**环境相关**一类，不算回归。
  ⚠ 上一轮这一行**只改了总数、没改分项**（仍写着 V3b-5 当时的 core 129 类 / 1347 例，
  与同句的 1737 例自相矛盾）⇒ 本轮据实修正。⚠ 例数只涨 6 而 golden 涨 79 例，是因为**一个 `@Test` 方法按清单跑完整段的 N 例**
  ——这是 vector-qa 系列既有的口径（F 段 45 例 / 55 golden、G0 段 32 例 / 159 golden 同理；
  I 段是 **5 个分组方法拍 57 例** + 8 个 Java-only，**H 段是 8 个分组方法拍 95 例** + 11 个 Java-only，
  **K 段是 13 个分组方法拍 30 例** + 8 个 Java-only，**J 段是 15 个分组方法拍 53 例**
  + 12 个 Java-only，**E 段是 6 个分组方法拍 79 例** + 2 个 Java-only——
  **6 个方法是十一批里最少的**，因为 E 段的六个分组各由**一个** `@Test` 按显式清单跑完
  （E0 5 / E2 8 / E3 18 / E4 17 / E5 14 / E6 17），再加一道 `@AfterAll`
  `sectionIsPartitionedAndCovered` 做**五分组 + E0 恰好铺满 79 例且与 golden 键集双向一致**的守卫）。
- `bash parity/verify-goldens.sh`：参与校验 **22 → 23** 条（✅ **V1a 已达 23**，
  本机实跑「一致 23 · 漂移 0 · 跳过 4」），全绿逐字节相同。
  ⚠ **V2b 不新增生成器条目**（仍是 23），但 `vectorqa` 那一条现在要**写两份输出**
  ⇒ 门禁的 `WATCHED` 早已覆盖 server 的 parity 资源目录，唯一动作是把 `--server-out=…`
  补进 README 的 bash 块（否则新 golden 不在漂移门禁里）。
  ⚠ **V3a / V3b-1 / V3b-2 / V3b-3 / V3b-4 / V3b-5 / V4 / V5 / V6 / V7 同样不新增生成器条目**（仍是 **23** 条：F / G0 / I / H / G / K / J / E / M **九段**都由
  `dump-vectorqa.js` 的 `--core-out` 那份产出），本机实跑「一致 **23** · 漂移 **0** ·
  生成器失败 **0** · 跳过 **4**」，门禁 md5 已随 **M 段**更新为 `5f80e76f7b56b82921fd5d0ed1edbae2`
  （**923 例 / 1743187 字节**；`auditstream` 那条 49 s、`vectorqa` 那条 <1 s）。
  ⚠ **V7 起 `vectorqa` 那一条要写三份输出**：`--core-out`（923 例，md5 **逐字未变**，仍是
  `5f80e76f7b56b82921fd5d0ed1edbae2`）+ `--server-out`（B 段 40 例，md5 仍
  `ae45e633a364d398a2b2147e53cbb594`）+ **新增的 `--routes-out`**（L 段 **182 例 / 471825 字节**，
  md5 `b70b488032ccd063d1d799c7241624e6`）。**README 的 bash 块已经把三个 `--*-out` 都列上了**
  （`verify-goldens.sh` 的命令清单**直接从那个块里抽**，所以第三份自动进了漂移门禁，
  脚本本身一行没改）；⚠ 三个都不能省——省了哪一个，那一份 golden 就**静默不参与校验**。
  ⚠ **复算命令的 `--core-out` 与 `--server-out` 都不能省**：省了 `--server-out`，B 段不重算，
  门禁会**静默漏掉**那份 40 例的 golden（V5 收尾时 `cmp` 实测两份都逐字节相同）。
  ⚠ 这一行 V3b-4 收尾时**漏改**（仍写着 H 段的 `dbc81c54…` / 677 例），本轮据实修正。
  ⚠ 确定性**三跑**实证：`/tmp/gb-vq-h5` / `h6` / `h7` 三个不同 `--work-dir`，
  两份产物两两 `cmp` 逐字节相同（server 那份 md5 三轮都是 `ae45e633…`，**逐字节未变**）。
- `python3 /tmp/tblcheck.py README.md docs/*.md`：**7/7 OK**（新增本文）。
- ⚠ **V8c 追加一条验收线**：`GET /api/vector-qa/env` 在**真起的 Spring 上下文**里必须 **200**
  （不是「直接构造 `VectorQaHttpRequest` 喂 router」那种对拍）⇒ 由
  `VectorQaControllerMappingTest` 把 **19** 条逐个 `getHandler` 钉住；
  真机那一发见 `../V9-host-runbook.md` §6 的第①步。
- **前端 `web/` 一行不改**，跑通全流程：上传 → 配置（含 dryRun 预览）→ 向量化 →
  库内质检 → 明细翻页/过滤/导出 → 相似度矩阵下载 → 等价组建议与保存 → 意图排除 →
  库外测试集上传与评测 → 克隆 → 取消 → 删除。
- Node 侧 54 个既有测试（40 core + 14 routes）**逐条勾选**为「已被 golden 某段覆盖」
  ⇒ **✅ V8 已交付对照表，见 §7.4**（54 行、逐条给出段名与代表例名，不复刻测试代码；
  **54 条全部有承接、0 条缺口**，表里引用的 **247** 个例名已逐个核对确实存在于三份 golden 的键集里）。
- **前端 `web/` 一行不改**这条**仍未在真环境跑过**（沙箱里没有 Node 服务与浏览器）⇒ 记为遗留：
  Java 侧的对拍已覆盖 19 个端点的**全部响应形状与响应头**（L 段 182 例逐字节），
  但「真前端点一遍」这步需要宿主机上做，清单见 `04-integration-guide.md` §8.2。

### 7.4 Node 侧 54 个既有测试 → golden 段/例名 对照表（**V8 交付物**，§0 的 **C8**）

> 纪律照 §0 **C8**：Node 的 54 个既有测试**只当行为清单逐条勾选**，断言一律以 golden 为准、
> **不复刻测试代码**。「对位例名」一列给的是**代表例**而不是穷举——一条 Node 测试往往
> 摊成 golden 里的十几例（例如第 **47** 条摊成 **15** 例），逐例清单在
> `03-parity-testing.md` §3.39 与三份 golden 的键集里。
> ⚠ 三处**跨段**要记清：① 第 **8** 条的 xlsx 那一半在 **server** 的 `xlsx` 段（V2b），
> csv 那一半在 **core** 的 `csv` 段（V2a）；② 第 **9** 条的「新的在前」这条**排序**语义
> 只有 HTTP 一面可观测 ⇒ 落在 server 的 `routes` 段；③ 第 **35 / 40** 条同时被
> `runparams` 与 `routes` / `evaluate` 两段钉（纯函数一面 + 端点一面）。

| # | Node 测试（`tests/vector-qa-{core,routes}.test.js`） | golden 段 | 对位例名（代表） |
| --- | --- | --- | --- |
| 1 | `vector-qa-core.test.js:83` suggestConfig：表头含 v0.1 三列时套用默认配置 | core `config` | `suggestConfigOnV01ThreeColumns` / `suggestConfigKeepsNameColumnWhenPresent` / `suggestConfigNullWhenRequiredColumnMissing` |
| 2 | `:98` normalizeConfig：kind 缺省为列名、`inLibrary` 缺省 true、分隔符不 trim | core `config` | `normalizeConfigEmptyObject` / `normalizeConfigTrimsStrings` / `normalizeConfigNonStringsBecomeEmpty` |
| 3 | `:106` 意图节点：自动识别「是否为意图」、取值 trim 去重、校验与汇总、去掉非意图 ID | core `config` + `texts` | `suggestIntentDetectsChineseYes` / `validateIntentNoColumnIsOk` / `intentSummaryNullWithoutIntentColumn` / `withoutIdsArrayDrop` |
| 4 | `:151` splitCell：依次按每个分隔符拆分并 trim | core `texts` | `splitCellChainedSeparators` / `splitCellTrimsEveryPart` / `splitCellNoSeparators` |
| 5 | `:156` extractTexts / buildPreview / uniqueTexts：ID trim、占位词、同 ID 去重、跨 ID 保留 | core `texts` | `extractTextsDedupesWithinIdAcrossFields` / `extractTextsKeepsCrossIdDuplicates` / `extractTextsPlaceholdersForEmptyValues` / `buildPreviewByKindFollowsFieldOrder` / `uniqueTextsDedupesAcrossIds` |
| 6 | `:180` validateConfig：列不存在 / 无字段 / ID 列兼作字段 / ID 重复都报错 | core `config` | `validateConfigIdColumnNotInHeaders` / `validateConfigEmptyConfigCollectsAllErrors` / `validateConfigSkipsDuplicateScanWhenErrorsExist` |
| 7 | `:197` queryWarnings：作查询的字段没有任何 ID 拆出 2 条及以上文本时提示 | core `texts` | `queryWarningsForFieldWithoutMultiSplit` / `queryWarningsEmptyWhenSomeIdSplitsTwo` / `queryWarningsIgnoresNonAsQueryFields` |
| 8 | `:206` xlsx 读入：数字类型 ID 给出前导零提示；csv 读入去 BOM | server `xlsx` + core `csv` / `config` | `readWorkbookNumericKindsKeepsRawTypes` / `readCsvBomStripped` / `readCsvBomInsideValueKept` / `validateConfigNumericIdWarning` / `extractTextsNumericIdAndName` |
| 9 | `:221` createTask / readTask / listTasks：全部任务新的在前；非法 ID 读不到 | core `task` + `ids` + `paths` | `createTaskWritesCompactJson` / `tasksOrderIsNewestFirst`（server `routes`）/ `validTaskIdRejectsRunIdShape` / `taskDirRejectsIllegalId` |
| 10 | `:236` writeVectors / readVectors：Float32 往返，长度不符时报错 | core `vectors` | `writeReadRoundtrip` / `dimMismatchThrows` / `emptyTextsWritesZeroBytes` / `nullRowThrows` |
| 11 | `:249` pruneExpiredTasks：已过期的 `task.json` 清理后目录不存在；未过期与运行中的保留 | core `ttl` | `pruneRemovesExpiredKeepsFreshSkipsBusy` / `isExpiredAtBoundary` / `ttlMsIsSevenDays` |
| 12 | `:262` pruneExpiredTasks：`task.json` 缺失时按目录修改时间判断；非任务目录不动 | core `ttl` | `pruneFallsBackToDirMtimeWhenTaskJsonMissing` / `pruneKeepsCorruptTaskJsonByMtime` / `pruneOnMissingRootIsEmpty` |
| 13 | `:273` cloneTask：复制原文件与配置，重新开始 7 天计时 | core `task` | `cloneTaskCopiesConfigAndResetsTtl` |
| 14 | `:310` 按段调用 embedTexts（`cache=read` 且回填 stats），行号与输入一致 | core `embed` | `embedAllSegmentationUsesSegmentSize` / `embedAllResumeHitRowsCarrySegmentBase` / `embedAllProgressEventSequence` |
| 15 | `:326` 断点续算：失败前成功的段复用，换模型后不复用 | core `embed` | `embedAllResumeHitSkipsService` / `embedAllResumeMissOnModel` / `embedAllResumeMissOnHash` / `embedAllSecondRunFullyResumed` |
| 16 | `:340` 取消：当前段返回后停止，不写该段 | core `embed` | `embedAllCancelAfterFetch` / `embedAllCancelBeforeSecondSegment` / `embedAllCancelCallSites` |
| 17 | `:351` 维度：与配置维度不同或彼此不一致 / 未启用 / 空向量三种错误 | core `embed` | `embedAllDimMismatchAgainstConfig` / `embedAllDimMismatchAcrossRows` / `embedAllDisabledThrows` / `embedAllEmbedFailedOnZeroLengthFirst` |
| 18 | `:363` 缓存一致性：有命中时抽第 1 条命中重算；不一致报错 | core `embed` | `embedConsistencySamplesFirstHitOnly` / `embedConsistencyNotOkThrows` / `embedConsistencyReasonZero` / `embedConsistencyNullWithoutHits` |
| 19 | `:379` embedQueries：按段请求，维度须等于任务向量维度 | core `embed` | `embedQueriesHappyPath` / `embedQueriesConfigDimGuard` / `embedQueriesRowDimGuard` / `embedQueriesWritesNothingToDisk` |
| 20 | `:390` 留一法（列内）：正确 / 误判 / 无法区分 / 无法评测，按 ID 汇总取最高分 | core `checks` + `ranking` | `runChecksLooColumns` / `judgeCorrectWithMargin` / `judgeWrong` / `judgeIndistinguishable` / `judgeNotEvaluable` / `judgeVoteModeComparator` / `topListBasic` |
| 21 | `:418` 留一法（列内）：多个查询字段各算一份，同一条文本在两列各作一次查询 | core `checks` | `runChecksLooColumnsWithMinQueries` / `runChecksLooByIdColumnPrefix` |
| 22 | `:446` 易混淆 ID 对：分级、诊断、方向计数、冲突列与证据 | core `pairs` + `csvexport` | `buildPairsIdenticalTwoIds` / `tiersConstant` / `diagnosesConstant` / `evidenceConstant` / `csvDirectionTextParts` / `csvDirectionTextNone` / `csvConflictTextSingleOmitsCount` / `csvConflictTextJoined` |
| 23 | `:479` 易混淆 ID 对：阈值可配置 | core `pairs` | `buildPairsLowMarginThreshold` / `buildPairsMustByWrongRate` / `buildPairsSuggestWhenRateBelowThreshold` / `buildPairsLowMarginPctZeroDisables` |
| 24 | `:491` 易混淆 ID 对：被 ≥3 个 ID 共用的文本单独列出，不展开成 ID 对 | core `pairs` + `csvexport` | `buildPairsSharedTextThreeIds` / `buildPairsSharedTextExactlyTwoIsIdentical` / `buildPairsSharedRowsSortByIdCountThenText` / `csvDetailTableSharedTextsThreeIds` |
| 25 | `:506` 易混淆 ID 对：等价组内的 ID 不成对 | core `pairs` + `equivalence` | `buildPairsSharedTextSuppressesEvidence` / `equivalenceIndexSingleGroup` / `groupOfUnknownId` |
| 26 | `:514` 最近邻：排除自身与跨 ID 相同文本；严格大于才算误判，相等记并列 | core `ranking` + `checks` | `nearestCombosNoKinds` / `nearestCombosDuplicateKinds` / `runChecksNearestCombos` / `runChecksSameIdEqualScores` |
| 27 | `:532` 留一法按 ID 体检：分级、主要被认成、按准确率与平均领先幅度排序；误判按名次分桶 | core `pairs` | `idHealthTiersKeyOrder` / `idHealthConfusedWithOrderAndCap` / `byIdAccuracyKeyOrderWithTopK` / `wrongByRankAllBuckets` / `wrongByRankTopKOneUsesMaxTwo` |
| 28 | `:559` 离群文本：按差值分级；标出留一法是否也判错 | core `checks` + `csvexport` | `runChecksOutlierSeverities` / `runChecksOutlierLooWrongTriState` / `csvDetailTableOutliers` |
| 29 | `:577` 分布 / 重复文本 / 覆盖 / 文本检查 | core `textchecks` + `checks` + `maths` | `textChecksNoRecords` / `fieldMissingZeroCountIsMissing` / `runChecksDuplicates` / `runChecksDistributionExact` / `csvDetailTableCoverageBelowMin` |
| 30 | `:594` 等价 ID：命中等价 ID 也算正确 | core `equivalence` + `ranking` | `equivalenceIndexSingleIdGroup` / `judgeGroupIsEquivalenceSet` / `judgeCorrectFoundFirstInGroup` |
| 31 | `:607` 等价 ID：与查询完全相同的等价 ID 文本一并留出 | core `equivalence` + `checks` | `equivalenceIndexEmptyGroups` / `judgeRankSkipsInGroupEvenWhenUnsorted` / `runChecksEquivalenceCopies` |
| 32 | `:627` 按同名生成等价 ID 候选：名称去首尾空格后相同为一组；排除的 ID 不参与 | core `equivalence` | `suggestEquivalenceGroupsByName` / `suggestEquivalenceExcludeNonIntentSkipsThem` / `parseEquivalenceEmptyString` |
| 33 | `:640` 候选库字段不影响留一法（只用于库外评测与完全相同文本检查） | core `runparams` + `ranking` | `splittableColumnsDefault` / `normalizeRunParamsPickFiltersByConfigOrder` / `normalizeRunParamsErrorNoLibraryFields` / `runChecksLooColumns` |
| 34 | `:649` normalizeRunParams：缺省值、越界回退、字段须为配置中的列 | core `runparams` | `normalizeRunParamsDefaults` / `normalizeRunParamsNullRaw` / `normalizeRunParamsAggregateTopkMean` |
| 35 | `:685` 排除非意图节点：去掉的 ID 既不作查询也不作候选，规模按参与的条目算 | core `runparams` + server `routes` | `normalizeRunParamsExcludeNonIntentExplicitTrue` / `normalizeRunParamsExcludeNonIntentNoIntentColumn` / `createRunExcludeNonIntentWithoutIdsIs400` / `matrixNotGeneratedWhenExcludingNonIntent` |
| 36 | `:703` rankIds：max / topkMean / vote 三种汇总 | core `ranking` | `rankIdsAggregateMax` / `rankIdsAggregateTopkMeanFewerThanK` / `rankIdsAggregateVote` / `rankIdsVoteTieBrokenByMax` |
| 37 | `:711` 相似度矩阵与 CSV：UTF-8 BOM、前两行 / 前两列为功能ID + 原文、需要时加引号 | core `checks` + `csvexport` | `matrixWriterHeaderOnly` / `matrixWriterRowsSixDecimals` / `matrixWriterCsvEscapes` / `csvToCsvHeaderOnly` / `csvToCsvGetterOverridesKey` |
| 38 | `:727` parseTestset：`expected_ids` 用「；」分隔，留空为负样本，未知 ID 提示 | core `evaluate` | `parseTestsetBasic` / `parseTestsetMissingExpectedColumn` / `parseTestsetHeaderNormalized` / `parseTestsetUnknownIdsExactly20` |
| 39 | `:740` runEvaluate：命中任一期望 ID 即正确；期望 ID 不在候选库则无法评测；有负样本时做拒识扫描 | core `evaluate` | `runEvaluateFull` / `runEvaluateNoNegatives` / `evaluateExportSurface` / `evaluateDetailColumnsTableOrder` / `rejectionSweepFractionalHiBounds` |
| 40 | `:760` runEvaluate：期望 ID 被排除（非意图节点）→ 无法评测并单独计数 | core `evaluate` + `runparams` | `runEvaluateExcludedExpected` / `normalizeRunParamsExcludeNonIntentDefault` |
| 41 | `vector-qa-routes.test.js:163` 前缀外不处理；OPTIONS 204；未知接口 404 | server `routes` | `routeOutsidePrefixIsUnhandled` / `routeMalformedUrlIsUnhandled` / `routeOptionsIs204WithThreeCorsHeaders` / `routeOptionsOnPrefixRoot` / `routeUnknownSegmentIs404` / `routeWrongMethodIs404` / `routeTooManySegmentsIs404` |
| 42 | `:171` 上传校验：扩展名、非 zip 内容、JSON 无效、请求体超过 20 MB | server `routes` | `createTaskWrongExtensionIs400` / `createTaskNotZipMagicIs400` / `createTaskMissingBase64Is400` / `createTaskEmptyBase64Is400` / `bodyInvalidJsonIs400` / `bodyOver20MbIs413` / `bodyChunksAfterTooLargeAreIgnored` |
| 43 | `:180` 任务不存在 / 非法 ID 一律 404；任务列表包含已上传任务 | server `routes` | `taskDetailMissingTaskIs404` / `taskDetailIllegalIdIs404Not500` / `tasksListsSeededTask` / `tasksIgnoresDirectoriesThatAreNotTaskIds` / `tasksListItemCarriesPreviewAndEmbeddingAndCounts` |
| 44 | `:190` 字段配置：未配置不能向量化；配置无效返回 `VECTOR_QA_CONFIG_INVALID` 与校验明细；有效配置返回预览 | server `routes` | `putConfigSavesTextsAndMarksConfigured` / `putConfigInvalidIs400WithValidationDetails` / `putConfigNoUniqueTextsIs400WithPreviewDetails` / `putConfigDryRunWritesNothing` / `startEmbedWithoutTextsIs409` |
| 45 | `:217` 向量化：全局串行排队、进度、向量化中拒绝其他操作；取消排队中 / 进行中的任务；失败后从断点重试 | server `routes` + core `embed` | `startEmbedReturnsTaskAndPositionZero` / `startEmbedSecondTaskQueuesAtPositionOne` / `startEmbedFailureWritesFailedWithProgress` / `startEmbedRemovesPartialDirAfterSuccess` / `putConfigOnEmbeddingIs409TaskBusy` / `cancelQueuedEmbedWritesFailedAtOnce` / `cancelActiveEmbedOnlyFlagsTheJob` |
| 46 | `:267` embedding 未启用 → `VECTOR_QA_EMBEDDING_DISABLED` | server `routes` | `envDisabledFoldsEmptyStringsToNull` / `envEnabledIsDoubleBangCoercion` / `startEmbedDisabledIs400` / `uploadTestsetDisabledIs400` |
| 47 | `:279` 库内质检：子进程结果与进程内直接计算一致；明细分页 / 筛选 / 导出；相似度矩阵下载 | server `routes` + core `worker` | `createRunSpawnsWorkerAndReturnsRunning` / `createRunRealWorkerWritesDoneAndMatrix` / `createRunChildExitCodeOneWritesStderrLastLine` / `createRunChildSignalWritesSignalName` / `itemsSecondPageIsSliced` / `itemsPageSizeAboveMaxFallsBackToDefault` / `itemsKeywordFilterMatchesAnyColumn` / `itemsFieldFilterOnUnknownFieldDropsEverything` / `itemsFormatRawReturnsJsonlRows` / `itemsUnknownCheckIs400WithTableList` / `itemsRunNotDoneIs409` / `exportDownloadsCsvWithBomAndCrlf` / `exportAppliesFiltersWithoutPaging` / `matrixDownloadHasContentLengthAndStreamedBody` / `matrixMissingIs404WithLongMessage` |
| 48 | `:363` 等价 ID：上传后作为参数发起质检；排队 / 运行中不能替换；取消运行 | server `routes` | `putEquivalenceSavesGroupsAndSummary` / `putEquivalenceEmptyTextRemovesFile` / `putEquivalenceUnknownIdsAreWarned` / `putEquivalenceWhileRunActiveIs409` / `putEquivalenceFileNameIsBasenameAndSliced` / `createRunUseEquivalenceWithoutListIs400` / `createRunRecordsEquivalenceSnapshot` / `cancelRunningRunSendsSigtermAndWritesCancelled` |
| 49 | `:401` 库外评测：上传测试集（csv）→ 查询向量化 → 子进程评测，结果与直接计算一致 | server `routes` + core `evaluate` | `uploadTestsetQueuesEmbeddingAtPositionZero` / `uploadTestsetCsvIsAccepted` / `uploadTestsetWrongExtensionIs400` / `uploadTestsetMissingQueryColumnIs400WithDetails` / `uploadTestsetDimMismatchIs400` / `uploadTestsetEmbedsToReady` / `uploadTestsetQueryDimMismatchFailsTheTestset` / `evaluateCreatesEvaluateRun` / `evaluateUnknownTestsetIs404` / `evaluateWhileEmbeddingIs409TaskBusy` / `itemsOnEvaluateRunUsesEvaluateTables` / `exportOnEvaluateRunFileNameSaysOutOfLibrary` |
| 50 | `:436` 意图节点：配置预览给出意图汇总；向量化后可改意图设置；运行记下排除的 ID | server `routes` | `putIntentSavesAndRecomputesValidation` / `putIntentDryRunWritesNothing` / `putIntentWithoutTextsIs409` / `putIntentInvalidColumnIs400WithValidation` / `putIntentClearingColumnDropsPreviewIntent` / `putIntentReturnsEquivalenceIntent` / `createRunRecordsIntentScope` / `createRunExcludeNonIntentWithoutTextsIs409` / `taskDetailEquivalenceIntentRecomputedOnColumnChange` / `suggestEquivalenceExcludeIgnoredWithoutIntentColumn` |
| 51 | `:534` 复制为新任务：只能复制向量已生成的任务，副本保留配置、重新计时 | server `routes` | `cloneTaskCopiesSourceAndResetsToUploaded` / `cloneTaskNotReadyIs409` |
| 52 | `:545` 删除：质检运行中也可删除，子进程被结束、目录删除 | server `routes` | `deleteTaskRemovesWholeDirectory` / `deleteTaskCancelsRunningChildWithSigterm` / `deleteTaskEscalatesToSigkillWhenSigtermIgnored` / `deleteTaskMissingIs404` |
| 53 | `:558` 服务重启：残留的向量化中 / 运行中状态改为 interrupted，可以从断点重试 | server `routes` | `maintenanceReconcilesInterruptedTasksOnStart` / `taskDetailReconcilesInterruptedBeforeReturning` / `runDetailReconcilesInterruptedBeforeReturn` / `tasksReconcilesEmbeddingWithoutJob` / `tasksReconcilesTestsetWithoutJob` / `tasksReconcilesQueuedRunWithoutJob` / `tasksReconcileLeavesRunFileAloneWhenAlreadyTerminal` |
| 54 | `:579` 过期清理（P0 ④）：任务列表接口顺带清理创建超过 7 天的任务 | server `routes` | `tasksPrunesExpiredTaskOnRead` / `tasksKeepsExpiredTaskWhileBusy` / `maintenancePrunesExpiredAndLogsOneLine` |

**勾选结论**：54 条**全部**有 golden 段承接，**0 条缺口**。分布是 core 的
`config` **5** 条 / `texts` **3** / `task`+`ids`+`paths` **2** / `vectors` **1** / `ttl` **2** /
`embed` **6** / `ranking` **2** / `pairs` **3** / `checks` **3** / `textchecks` **1** /
`equivalence` **2** / `runparams` **2** / `csvexport` **1** / `evaluate` **3**（**40** 条，
多数一条压两段），加 server 的 `xlsx` 与 `routes`（**14** 条，其中第 **47** 条还要 core 的
`worker` 段一起钉）。⚠ 与 §7.1 那张段表的对应关系：**A**=`ids`+`paths`+`task`+`ttl`+`vectors`+
`jsonl`+`atomic`、**C**=`csv`+`workbook`、**D**=`config`+`texts`、**E**=`embed`、**F**=`maths`、
**G0**=`equivalence`+`runparams`+`ranking`、**G**=`checks`、**H**=`pairs`、**I**=`textchecks`、
**J**=`evaluate`、**K**=`csvexport`、**M**=`worker`、**B**=server `xlsx`、**L**=server `routes`。

---

## 8. 工作量评估

### 8.1 代码量推算（按本工程已实测的膨胀比）

- 已移植部分：Node **26000 行**（`server.js` + 两个 routes + `tools/*`，**V7 之后含 vector-qa 的 3079 行 ⇒ Phase 4 的 Node 侧已全部计入**）
  → Java 主代码 **74580 行**（**V8h 之后**：core **136** 文件 / **56038** 行 + server **78** 文件 / **18542** 行）
  ⇒ 膨胀比 **2.87×**（⚠ 这一行**每批都要复算**：**V8h 之后分子再 +123（全在 server、全在 vector-qa 计数内）、
  分母仍 +0 ⇒ 比值从 2.86× 微升到 2.87×**——「关停日志与 logging 系统 teardown 的发生顺序」同样在 Node 侧
  **没有对位物**（单线程 + `console.log` 天生直达 stdout，既没有两条关停路径、也没有「框架会把日志系统停掉」这回事）；
  **V8g 之后分子再 +15（全在 server、全在 vector-qa 计数内）、
  分母仍 +0 ⇒ 比值仍是 2.86×**——取消对 `pumpRuns()` 的**原子性**同样在 Node 侧**没有对位物**
  （Node 是单线程 ⇒ 那个取消循环**天生原子**，压根没有「waiter 清掉活跃位后队列自己往前走」这回事）；
  **V8f 之后分子再 +73（全在 server、全在 vector-qa 计数内）、
  分母仍 +0 ⇒ 比值仍是 2.86×**——关停双路径的**并发互斥**同样在 Node 侧**没有对位物**
  （Node 只有一个 `pruneTimer`、没有「两条关停路径」，`cancelAllInFlight()` 本身就是 Java 独有的）；
  **V8e 之后分子再 +209（全在 server，其中 vector-qa 计数内 +194、
  org-graph 侧 +15）、分母仍 +0 ⇒ 比值从 2.85× 微升到 2.86×**——wire 面与关停日志面同样在 Node 侧
  **没有对位物**（Node 的 `res.writeHead` 把字面量原样写上线路、`console.log` 天生直达 stdout，
  「谁在哪一层把它写出去」「关停时刻哪个日志门面还活着」都不是一段可移植的代码）；
  **V8d 之后分子再 +136（全在 server）、分母仍 +0 ⇒ 比值仍是 2.85×**——Servlet 派发面同样在 Node 侧**没有对位物**（Node 的分发器
  直接挂在 `server.js` 的 `req` 上、天生第一手，「谁在什么位置答 `OPTIONS`」不是一段可移植的代码）；
  **V8c 之后分子 +15、分母 +0 ⇒ 比值仍是 2.85×**——注册路径面同样没有对位物（Node 的分发器
  由宿主挂载点决定谁调它）；**V8b 之后分子 +168（server +167 / core +1）、分母 +0
  ⇒ 比值从 2.84× 微升到 2.85×**——关停面在 Node 侧**没有对位物**（Node 的 fork 子进程
  靠 `process.on('disconnect')` 自己退），分母**不动**，所以这一批是「纯分子」；
  V7 + V8 之后分子 +4059（server +3882 / core +177）、
  分母 +3079 ⇒ 比值从 3.04× **降**到 2.84×，因为 `routes/vector-qa.js` 是 vector-qa 七个文件里
  **代码密度最高**的一个（855 行代码 / 998 行，注释只占 57 行），而 Java 侧的 4059 行里
  有 **1745 + 793 = 2538 行是测试夹具**不算主代码 ⇒ 主代码净增其实只有 **3757 行新写 + 128 行扩既有**
  （⚠ **V8 各 +8 行注释**：`VectorQaDetailRows` 169 → **177** 记在「新写」、`InProcessVectorQaWorker`
  131 → **139** 记在「扩既有」；V7 当时的值是 3749 + 120），
  对 998 行 Node 是 **≈3.9×**、对 855 行代码是 **≈4.5×**，与全域均值同档；
  ⚠ **V8e 之后这一组数是 4194 行新写 + 175 行扩既有 + 29 行装配注释**（**V8e 只 +194（vector-qa 计数内）**：
  新写 `server/web/ContentTypeWriter` **155**、扩既有 `VectorQaController` **+15** 与
  `VectorQaLogSink` **+24**；⚠ 另有 org-graph 侧 `AuditStreamController` **+8** 与
  `GraphBuilderToolsController` **+9**（纯 javadoc）**不计入** vector-qa；
  **V8d 只 +136**：
  新写 `server/web/VectorQaOptionsFilter` **108**、扩既有 `VectorQaController` **+5**
  （抽出 `urlOf`，controller 与 filter 共用同一份 URL 拼法）、装配
  `GraphBuilderServerConfiguration` **+23**（第 27 个 `@Bean` 的 javadoc 16 行 + 注解与方法 5 行
  + 空行 1 + import 1）；**V8c 那 +15** 全在 `VectorQaController` 的类注释里：
  那条「两级 `@RequestMapping` 是拼接不是覆盖」的警示段；
  **V8b 那 +168** 是新写 `VectorQaJobRegistry` +67、`VectorQaMaintenance` +92，扩既有
  `ForkedJvmVectorQaWorker` +2、core 的 `VectorQaWorkerMain` +1，装配注释
  `GraphBuilderServerConfiguration` 的 `vectorQaMaintenance` Bean +6）
  ⇒ 与 `routes/vector-qa.js` 那 **13** 个类的合计 **3757 → 3916 → 3931 → 4044 → 4238 → 4311 → 4326 → 4449**
  （≈3.8× → ≈3.9× → ≈3.9× → ≈4.1× → ≈4.2× → ≈4.3× → ≈4.3× → **≈4.5×**；4449 = server 的 13 个类 **4272** + core 的
  `VectorQaDetailRows` **177**，对 998 行 Node）对得上；
  ⚠ **V8f 那 +73** 全在这一组里：`VectorQaJobRegistry` **+63**（`cancelAllInFlight()` 的逐 job 认领
  + `releaseClaims` + 两段 javadoc）、`VectorQaMaintenance` **+10**（两处假 javadoc 据实纠正）；
  ⚠ **V8g 那 +15** 也全在这一组里、**类数不变**：只有 `VectorQaJobRegistry` **+15** ⇒ **1280**
  （把「认领」与「逐个取消」并进**同一次**持锁 + 三段 javadoc 据实纠正）；
  ⚠ **V8h 那 +123** 也全在这一组里、**类数不变**：`VectorQaMaintenance` **+108** ⇒ **296**
  （「**关停轮次闩**」：`roundLock` + `roundLatch` + `enterRound()` / `exitRound()` + 上界常量
  `ROUND_JOIN_MILLIS` ≈ **11 s**）、`VectorQaLogSink` **+15** ⇒ **99**（据实补上「换了 SLF4J 也**不**保证
  接收方那一刻还活着」那条边界）；⚠ `VectorQaJobRegistry` **一行未改**（md5 仍 `e5edf72c…`）；
  V6 之后是 69782 / 3.04×，⚠ **V4 那一轮漏改了这一行**，仍写着 V3b-5 之后的 66674 / 2.91× ⇒ 当时据实补上；
  V5 之后是 68462 / 2.99×，
  V4 之后的值按「V5 只新增 4 个主类、未改既有主文件」反推是 **67696 / 2.95×**，
  V3b-5 之后是 66674 / 2.91×，V3b-4 之后是 66051 / 2.88×，V3b-3 之后是 64822 / 2.83×，V3b-2 之后是 63408 / 2.77×，V3b-1 之后是 62873 / 2.74×，V3a 之后是 61810 / 2.70×，V2b 之后是 61238 / 2.67×，V2a 之后是 60526 / 2.64×，V0 估方案时是 57591 / 2.51×）。
- vector-qa Node **3079 行** ⇒ Java 主代码 **≈ 7700 行**（区间 7000–8500，含 Javadoc）。
  **V1a 实测校准**：`store.js` 257 行 → `core/vectorqa/` 4 个类 **844 行**（**3.28×**，
  比全域均值高——存储层的 Javadoc 要把「为什么这么写」讲清楚，且 Java 没有默认参数与
  解构赋值，`files.*` 的 14 个路径只能一个个写成方法）。
  **V2a 实测校准（比 V1a 更极端）**：`workbook.js` 37 行里的 CSV 通道（≈30 行）→
  **881 行**（`VectorQaCsv` 577 + `VectorQaWorkbook` 138 + `JsUtf8` 123 + 异常类 43）
  = **≈ 29×**——因为真正的语义在 `node_modules/xlsx/xlsx.js` 里，
  **Node 侧的行数根本不反映工作量**。
  **V2b 实测校准**：xlsx 通道（`readWorkbook` 只有 7 行 Node）→ **净增 ≈ 675 行**
  （新增 1058 − `PoiXlsxTextExtractor` 收缩 383），而其中 **541 行是从 2D-2 的
  `PoiXlsxTextExtractor.Grid` 里「提出来的」而非新写**（`SheetJsCell` 219 + `SheetJsRange` 150
  + `SheetJsGrid` 172）⇒ **真正新写只有 ≈ 517 行**：`VectorQaBinaryFormats` 200 +
  `JsNumberNode` 142 + `PoiWorkbookReader` 92 + `WorkbookReader` 42 + 装配 41。
  **V3a 实测校准（分母第一次有意义）**：`checks.js` 1061 行里的**数值核**约 **110 行 Node**
  （`buildDataset` + 九个纯数值函数 + 五个常量）→ **572 行新写**（`VectorQaMaths` 384
  + `VectorQaDataset` 188）= **≈ 5.2×**，是四批里**最接近全域均值（2.70×）的一次**——
  因为这批既没有第三方语义要复刻（不像 V2a/V2b 要抠 SheetJS），也没有存储/文件层的路径枚举
  （不像 V1a）。多出来的部分几乎全是 **Javadoc 里的口径证明**：`HIST_BINS` 写死 `100`
  与 `(int) round(2/0.02)` 的等价证明（#235）、`round4` 的「先除后舍」在 1e11 量级分叉
  的反例（#234）、`Stats.toJson()` 与 golden 的 `describeToJson` 两套形状为什么不能合一。
  **V3b-1 实测校准（分母同样有意义）**：`checks.js` 里的**前置纯函数**约 **166 行 Node**
  （等价 ID 四件套 64 + `normalizeRunParams` 含三个内嵌小函数 47 + `splittableColumns` 4 +
  两个常量 2 + `nearestCombos` 6 + `rankIds` 19 + `compareFor` 4 + `judge` 17 + `topList` 3）
  → **1060 行新写**（`VectorQaEquivalence` 370 + `VectorQaRunParams` 327 + `VectorQaChecks` 363）
  = **≈ 6.4×**，比 V3a 的 5.2× 略高。多出来的部分同样几乎全是 **Javadoc 里的口径证明**：
  `intIn` 与 `numIn` 对 `null` / `''` / boolean 的**相反**处理、`minQueries` 的默认值就是 `null`
  （⇒ 条件表达式的拆箱陷阱，#240）、`knownIds` 的**三态**（#237）、ID 平票兜底是
  **UTF-16 码元序**且压过 Map 插入序、`compareFor('vote')` 的 `||` 对 **0 / -0 / NaN 都短路**、
  `topList` 的 `slice(0,-1)` 是「去掉末尾一条」。⚠ 这批**一个类拆成三个**（原计划只有一个
  `VectorQaChecks`）：1061 行的 `checks.js` 里「不碰数据集的前置纯函数」与「十项明细的编排」
  是两层完全不同的抽象，混在一个类里 Javadoc 会互相打架。
  **V3b-2 实测校准（分母最小、倍率最高）**：`checks.js` 里的**文本体检**只有 **≈78 行 Node**
  （`textChecks` 在 `:900–:976` 共 77 行 + `:27` 那一行 `PLACEHOLDER_RE`）→ **538 行新写**
  （`VectorQaTextChecks` 420 + `core/json/JsObjectKeys` 118）= **≈6.9×**，
  是六批里**倍率最高**的一次（V3b-1 是 6.4×、V3a 是 5.2×）。原因不是逻辑复杂——
  `textChecks` 只有三个循环——而是**两笔一次性开销**：
  ① **八个 record 各带一个 `toJson()`**，而**五组键序 + 三张表各异的行键序**全是契约
  （前端 `Record<string, …>` 直接按 JSON 键序渲染），每个 record 都要写 Javadoc 说明
  「为什么是这个序」；② `JsObjectKeys` 那 118 行是**为这一批新建的通用件**
  （JS 的 own-property 键序），它的 Javadoc 要把 `MAX_ARRAY_INDEX = 2^32-2`、
  前导零、负号、长度上限四条边界一次讲清（台账 **#236** 的纪律 12 只解决了语料侧，
  Java 侧仍要能算出同一个顺序）。⚠ 这笔开销是**一次性**的：`JsObjectKeys` 之后
  V3b-3（`buildPairs` 的 `DIAGNOSES` / `EVIDENCE_*` 键）与 V3b-5（CSV 的列键）都会直接复用。
  ⚠ V2b 那批的膨胀比看似最低（7 行 Node → 517 行新写 ≈ 74×），但**分母没有意义**：
  `readWorkbook` 那 7 行背后是 SheetJS 的 zip 解包 + BIFF8 解析 + `sheet_to_json`，
  Java 侧靠 POI 白拿了前两者，只有第三层（`make_json_row` 的四分支）要自己复刻。⇒ 按行数推算对 vector-qa **不可靠**：
  剩余 ~~≈ 581~~ → ~~≈ 411~~ → ~~≈ 239~~ → **≈ 105 行 Node**（**只剩 `worker.js`**；⚠ **`checks.js` 到 V3b-5 已整文件清零**：账面
  1061 − V3a 的 110 − V3b-1 的 166 − V3b-2 的 78 − V3b-3 的 237 − V3b-4 的 300 − **V3b-5 的 52** = **118**，
  那 118 行是 `module.exports`（`:1028–:1061`，34 行，已作为 `CHECKS_EXPORTS_SOURCE` **机械抽取进 golden**）
  + 注释与空行 ⇒ **没有一行待移植的代码**。上一轮写的「`checks.js` 剩 ≈170」是**按批次行数相减的账面值**，
  把导出表、注释与空行都算成了待移植代码 ⇒ 本轮据实修正）
  / `worker.js` 105；⚠ **`evaluate.js` 到 V4 也已整文件清零**：172 行 =
  **161 行代码** + 8 行文件头注释 + 空行，`module.exports` 那 1 行（4 个导出名）已作为
  `EVALUATE_EXPORTS_SOURCE` **机械抽取进 golden** ⇒ 与 `checks.js` 同法，**账面余额再一次据实修正**；
  ⚠ **`embed.js` 到 V5 是第三次同样情形的据实修正**：账面 134 行 = **103 行代码**
  （含 `'use strict';` 与 `module.exports` 那 **1** 行 / **5 个导出名**，已作为
  `EMBED_EXPORTS_SOURCE` **机械抽取进 golden**）+ **21** 行注释 + **10** 行空行
  ⇒ **没有一行待移植的代码**，V5 交付时**整文件清零**
  ⇒ **Phase 4 只剩 `worker.js` 一个 Node 文件没动**（105 行，属 **V6**）；
  ⚠ **`worker.js` 到 V6 是第四次同样情形的据实修正**：账面 105 行 = **85 行代码**
  + **13** 行注释 + **7** 行空行（实测），V6 交付时**整文件清零**
  ⇒ ⚠ **`tools/vector-qa/` 七个 Node 文件到此全部移植完毕**，Phase 4 只剩
  `routes/vector-qa.js`（**998 行 / 19 个端点**）属 **V7a + V7b**；
  ⚠ **`routes/vector-qa.js` 到 V7 是第五次同样情形的据实修正**：账面 998 行 = **855 行代码**
  + **57** 行注释 + **86** 行空行（实测），V7 交付时**整文件清零**
  ⇒ ⚠⚠ **Phase 4 的 Node 侧到此一行不剩**：`routes/vector-qa.js` 998 + `tools/vector-qa/*` 2081
  = **3079 行全部移植完毕**，**V8 是纯验证批（✅ 已交付：92 处反向验证 · 零语料改动）、V9 只剩文档与联调**）
  里**已经没有第三方形态**（原先「只有 `checks.js` 会再撞 numpy 口径」这句随 V3b-5 失效——
  分位数与直方图 **V3a 就已落地**），
  保守取 **4.0×** ⇒ 剩余 core ~~≈ 950~~ → ~~≈ 500~~ → **0 行**（⚠ **七个文件全部清零**，
  core 侧再没有待移植的 Node 代码。`worker.js` 的 105 行实测配 **1169 行** Java
  = core 的 `VectorQaWorker` 321 + `VectorQaWorkerMain` 273 + server 的
  `VectorQaWorkerLauncher` 95 + `ForkedJvmVectorQaWorker` 371 + `InProcessVectorQaWorker` 109
  ⇒ **≈11.1×**，是本工程**分母有意义**的批次里最高的一次；原因不是逻辑复杂，而是
  §8.2 那行原估的 ≈500 **要把 SPI + 两个实现一起装进去**，而 Node 侧那 105 行里
  **一行进程管理代码都没有**——`spawn` 那半在 `routes/vector-qa.js` 里，属 **V7b**），
  加上已落地的 **11227**（core）与 server 侧 **≈ 2000**
  （§8.2 给 `routes/vector-qa.js` 那行估 **≈2400**，扣掉 V2b 已落地的 SPI + adapter + 装配 **175** 行；
  ⚠ fork / in-process 两个 launcher 实现已计在 `worker.js` 那行的 ≈500 里，**不重复计**）
  ⇒ 全域合计 ~~≈ 11100~~ → ~~≈ 11600~~ → ~~≈ 12400~~ → **≈ 13000 行**（⚠ 与 `README.md` 的口径对齐：
  上一轮 README 已上修到 12400、本文还停在 11600，V3b-4 收尾时一并修正；
  已**超出**原估的 7000–8500 区间，但**V3b-5 之后仍不上修**——`checks.js` 已整文件清零、
  余额从 ≈1650 降到 ≈950、已落地从 8712 升到 **9734**，两者相抵后**净增 ≈320** ⇒ 9734 + 950 + 2000 = **12684 ≈ 12700**；
  ⚠ **V5 之后是第四次同样的相抵**：`embed.js` 也整文件清零、余额从 ≈950 降到 **≈500**、
  已落地从 9734 升到 **10500**（+766），两者相抵后**净增 ≈316** ⇒ 10500 + 500 + 2000 = **13000**
  （≈ 12700 → **13000**，与 README 的口径同步上修）；
  ⚠ **V6 之后是第五次**：`worker.js` 也整文件清零、**core 侧余额从 ≈500 降到 0**、
  已落地从 10500 升到 **11227**（+727），两者相抵后**净增 ≈227** ⇒ 11227 + 0 + 2000 = **13227**
  （≈ 13000 → **≈ 13200**，与 README 的口径同步上修）；
  ⚠ **剩下的 ≈2000 行全在 server 侧**（`routes/vector-qa.js` 的 19 个端点 +
  `VectorQaService` / `VectorQaJobRegistry` / `VectorQaRunLauncher` / `VectorQaMaintenance`），
  属 **V7a + V7b**（✅ **已交付**，两半合并成一轮 **V7**）；
  ⚠ **V7 + V8 之后是第六次、也是收官的一次**：`routes/vector-qa.js` 整文件清零
  ⇒ **server 侧余额从 ≈2000 降到 0**；core 已落地从 **11227** 升到 **11405**（+177 是新类
  `VectorQaDetailRows`，⚠ V7 落地时是 169、V8 抽 `jsonValue` 包内 seam 后 177；再 +1 是
  **V8b** 给 `VectorQaWorkerMain` 改的那行注释），
  server 已落地**实测 5693 行**（V2b 的 6 个 **716** + V6 的 3 个 **705** + V7 起始的那一组 **4272**（**V8d 起是 12 个类 3867**、**V8e 起是 13 个类 4061**、**V8f 起是 13 个类 4134**、**V8g 起是 13 个类 4149**、**V8h 起是 13 个类 4272**，台账 **#280 / #281 / #284 / #286 / #288**）；
  ⚠ V8b 的 **+161**、**V8c 的 +15** 与 **V8d 的 +113** 摊在后两组里：`ForkedJvmVectorQaWorker` +2 记在 V6 那组、
  `VectorQaJobRegistry` +67、`VectorQaMaintenance` +92 与 **`VectorQaController` +15（V8d 再 +5 ⇒ 124、V8e 再 +15 ⇒ 139）** 记在 V7 那组，**V8d 新增的 `VectorQaOptionsFilter` 108** 与 **V8e 新增的 `ContentTypeWriter` 155**、**V8e 给 `VectorQaLogSink` 的 +24** 也记在那一组 ⇒ 那组从 11 个变 **12 个**、再变 **13 个**；
  ⚠ **V8f 的 +73** 也全摊在这一组里、**类数不变**：`VectorQaJobRegistry` 再 **+63** ⇒ **1265**、`VectorQaMaintenance` 再 **+10** ⇒ **188**；
  ⚠ **V8g 的 +15** 同样全摊在这一组里、**类数不变**：只有 `VectorQaJobRegistry` 再 **+15** ⇒ **1280**；
  ⚠ **V8h 的 +123** 也全摊在这一组里、**类数不变**：`VectorQaMaintenance` 再 **+108** ⇒ **296**、
  `VectorQaLogSink` 再 **+15** ⇒ **99**）
  ⇒ **全域 vector-qa 合计实测 17098 行 / 53 个类**（≈13200 → **实测 17098**，
  与 `README.md` 的口径同步上修；对 Node 的 3079 行是 **≈5.6×**）。
  ⚠ **原估那 ≈2000 行严重偏低**（实测 5693 是它的 **2.8×**）：估的时候只算了
  「19 个端点 + 四个类」，没算 `VectorQaJobRegistry` 那 **1280 行**的队列状态机
  （两条全局串行队列 + 位置号 + 取消 + 删除 + 重启恢复 + `prune`），也没算 `web/` 那
  **五个**「只为对拍而存在」的类（`VectorQaHttpRequest` / `VectorQaHttpResponse` /
  `VectorQaQuery` / `VectorQaRouteContext` / `VectorQaController`，合计 **472 行**：`VectorQaController` 104 → 119（**V8c**）→ **124**（**V8d** 抽出 `urlOf`）→ **139**（**V8e** 让 `Content-Type` 改走 `ContentTypeWriter`）；
  38 + 88 + 120 + 87 + 139 = **472** 真加过一遍）。
  ⚠ **余额到此归零**：Phase 4 再没有一行待移植的 Node 代码，**V8 是纯验证批**
  （零语料改动 ⇒ 三份 golden 的 md5 逐字未变），**V8b 补的是 Node 侧压根没有的那一面**
  （父进程关停保险，**+168 行对应 0 行 Node**，同样零语料改动），
  **V9 只剩 nginx 灰度切换与前端真机联调**（两步都要宿主机 ⇒ 记为遗留）；
  原因见 V2a / V2b / V3a / V3b-1 / V3b-2 / V3b-3 / V3b-4 / V3b-5 / **V5** 九次校准：Node 的行数**不反映**工作量，
  而 Javadoc 里的口径证明是 Java 侧独有的开销）。
  **V3b-3 实测校准（分母中等、倍率回到均值）**：`checks.js` 的**易混淆 ID 对与判定汇总**
  **≈237 行 Node**（七个函数 + 九组常量）→ **1399 行新写**（`VectorQaPairs`，另把
  `VectorQaMaths` 的排序核提成公共 `sortValues`，384 → 399）= **≈5.9×**，
  低于 V3b-2 的 6.9×、与 V3b-1 的 6.4× 同档。⚠ 原因是**上一批的一次性开销已经付掉了**：
  `JsObjectKeys` 这批**压根没用到**（H 段「键来自用户数据」的容器在 Node 侧全是 `Map`、
  恒插入序，唯一的普通对象 `idHealth().tiers` 键来自**常量** `ID_TIERS` ⇒ `LinkedHashMap` 就够），
  而 record + `toJson()` + 键序 Javadoc 那笔开销与 V3b-2 同源、边际成本更低。
  ⚠ 但这一批**多出一笔 V3b-2 没有的开销**：`buildPairs` 一个函数就有 **138 行 Node**、
  产物是**五级排序键 + 四类证据 + 冲突列 + 共享文本**四张表交织，
  Javadoc 要把「三级分层为什么互斥」「`_sort` 为什么排完就 `delete`」
  「`pairLowMarginPct` 的区间为什么是 `[0,50]`」逐条写清 ⇒ 单个函数的放大率远高于均值。
  **V3b-4 实测校准（分母最大、倍率首次落到 4×）**：`checks.js` 的**库内质检主体**
  **≈300 行 Node**（`runChecks` **288 行全函数体** + `openMatrixWriter` 15 行 + `csvCell` + 两组分级常量）
  → **1229 行新写**（`VectorQaChecks` 363 → **1390** + **新建** `VectorQaMatrixWriter` **157**
  + **新建** `VectorQaCsvExport` **45**）= **≈4.1×**，比 V3b-3 的 5.9× 低一截、也是 V3b 五批里最低的。
  ⚠ 原因是 `runChecks` **只写编排层**：十项明细的分位数 / 直方图 / 排序走 F 段的 `VectorQaMaths`
  （`quantile` / `makeFineHistogram` / `sortValues`）、ID 对与判定走 H 段的 `VectorQaPairs`
  （`buildPairs` / `summarizeJudged` / `idHealth` / `wrongByRank`）、等价组与运行参数走 G0 段的
  `VectorQaEquivalence` / `VectorQaRunParams`、文本体检走 I 段的 `VectorQaTextChecks`
  ⇒ **一个新算法都没写**，前四批的投入在这一批集中回本。
  ⚠ 但**多出两个新类**，且都是 golden **抓不到写盘字节**的部分：`VectorQaMatrixWriter` 的**字节级写盘**
  （BOM 只在文件开头一次 / 行尾恒 CRLF / 前两行表头各**两个**前导逗号 / `toFixed(6)` /
  `.tmp`→改名原子落盘 / `abort` 删 tmp，台账 **#252**）与 `VectorQaCsvExport` 的 `csvCell`
  （引号翻倍 + 前导 `=`/`+`/`-`/`@` 的制表符前缀）⇒ 只能靠 **13 个 Java-only 断言**钉住；
  另加 **21 个 record** 的键序 Javadoc（`summary.pairs` 的 `ids` 恒在最前、`outliers[]` 的三个派生键
  恒在最后 ⇒ 需要 `OutlierDraft` 中间态）。
  **V3b-5 实测校准（分母最小、倍率最高，但性质与 V2b 完全不同）**：`checks.js` 的 **CSV 导出面**
  只有 **52 行 Node**（`:975–:1026`：`pct` 1 + `directionText` 7 + `conflictText` 4 + `evidenceText` 5
  + `BY_ID_COLUMNS` 2 + `DETAIL_COLUMNS` **22** + `toCsv` 5 = **46 行代码** + 3 行注释 + 3 行空行）
  → **623 行新写**（`VectorQaCsvExport` 45 → **668**）= **≈12.0×**，是**分母有意义**的批次里最高的一次
  （此前居首的是 V3b-2 的 6.9×）。⚠ 倍率回升**不是**因为逻辑复杂（`toCsv` 只有三行、
  `runChecks` 那种编排一个都没有），而是因为**这一面全是契约、没有一行是算法**：
  ① **101 列的列序与中文表头**逐列写死（11 个具名列常量 + `DETAIL_COLUMNS` 用 `LinkedHashMap` 保键序），
  ② `Column` record 要用 `get` / `plain` **两个函数位**承接 JS 的 `c.length > 2`
  ——三元组「第三项可以不存在」在 Java 里没有对应物，`hasGetter()` 就是那条判据，
  ③ `looById` 的 `...BY_ID_COLUMNS` **展开语法**要靠私有 `lift` 把 10 列**抬**到另一个 record 上
  （共享定义不许抄第二份：`evaluate.js:167` 的 `oosById` 也 `concat` 它，✅ **V4 已直接复用**——
  `oosByIdColumns()` 用 `addAll(VectorQaCsvExport.BY_ID_COLUMNS)`，**前 10 列是同一批 `Column`
  实例**、且**不需要** `lift`，因为行类型同为 `IdAccuracy`），
  ④ 11 张表各一段 Javadoc 说明「这张表的行对象是谁、getter 为什么这么拼」。
  ⚠ 与 V2b 的 74× 不同，**这里的分母是真实工作量**：Node 那 52 行之所以短，
  是因为数组字面量 + 展开语法 + 模板串把 101 列压进了 22 行 ⇒ 「按 Node 行数估 Java 行数」
  在**列定义表**这种形态上第二次失效（第一次是 V2a 的 SheetJS）。
- 测试代码：本工程 测试/主代码 ≈ **0.95×**（57346/60526）⇒ **≈ 6500–8500 行**。
  **V1a 实测**：844 行主代码配 **2024** 行测试（夹具 `VectorQaGolden` 459 + 6 个对拍类 1565）
  = **2.40×**，远高于均值——golden 对拍类天然比主代码长（每例都要拼一个与 golden
  **同键同序**的产物，外加分组 `@DisplayName` 与口径说明）。
  **V2a 实测**：881 行主代码配 **1090** 行测试（夹具 +153、2 个对拍类 937）= **1.24×**，
  比 V1a 低一半——CSV 通道的 87 例走的是**同一套走表断言**（`assertReadCsv(names)`），
  每例不另写方法；`workbook` 段 22 例同理。
  **V2b 实测**：净增 675 行主代码配 **1110** 行测试（`VectorQaWorkbookGolden` 381 +
  `PoiWorkbookReaderTest` 424 + `WorkbookReaderConfigurationTest` 72 + `VectorQaBinaryFormatsTest` 233）
  = **1.64×**，比 V2a 高——B 段虽然同样走「一套走表断言 + 用例名清单」，但**多了两块 V2a 没有的开销**：
  ① 夹具要自带 18 个二进制文件的装载与「按名取夹具」的还原接缝；
  ② `VectorQaBinaryFormatsTest` 那 6 例是**手抄 `xlsx.js:23706` 的 14 条分支表**（造不出夹具，见纪律 11）。
  按 1.7× 取中重算，剩余 ≈5900 行主代码 ⇒ **≈ 10000 行测试**，
  Phase 4 合计 ≈13000 行（原估 7000–9000 仍偏低）。
  **V3a 实测**：572 行主代码配 **1295** 行测试（夹具 `VectorQaGolden` 740 → **1147**（+407）、
  `VectorQaDatasetTest` 332 行 / 19 方法、`VectorQaMathsTest` 556 行 / 26 方法）
  = **2.26×**，与 V1a 的 2.40× 同档、比 V2a/V2b 高一截——数值面的每一例都要**手拼一个与
  golden 同键同序的产物**（八键 `Stats`、f32 行还原、`[输入, 输出]` 二元组表），
  而且 55 例里有 **14 个 Java-only 断言**（golden 表达不了的：`-0.0` 与 `0.0` 的位模式区分、
  `HIST_BINS` 是推导量、`CHECKS_EXPORTS_SOURCE` 的 32 个导出名逐个存在于源码串里）。
  **V3b-1 实测**：1060 行主代码配 **1462** 行测试（夹具 `VectorQaGolden` 1147 → **1644**（+497）、
  `VectorQaEquivalenceTest` 314 行 / 12 方法、`VectorQaRunParamsTest` 273 行 / 8 方法、
  `VectorQaRankingTest` 378 行 / 12 方法）= **1.38×**，比 V3a 低三分之一——
  G0 段 **159 例**走的是「**一个 `@Test` 按用例名清单跑完整段**」的口径（32 个方法拍 159 例），
  与 V2a 的走表断言同型；夹具那 +497 行里近一半是 **15 个还原接缝**（两个哨兵的 `revive`、
  `rankItems` / `scored` / `ranked` / `nameMap` / `group` / `runParamsConfig` 等）。
  **V3b-2 实测**：538 行主代码配 **632** 行测试（夹具 `VectorQaGolden` 1644 → **1769**（+125）、
  `VectorQaTextChecksTest` **507 行 / 13 方法**）= **1.17×**，是六批里**最低**的一次——
  I 段 **57 例**只用了 **5 个分组方法**（每组一份显式用例名清单，五份合起来恰好 57、不重不漏），
  另 **8 个** Java-only；夹具那 +125 行里几乎没有新接缝，因为**入参还原接缝是局部写在测试类里的**
  （`records()` / `run()` / `project()` / `keys()` / `pairs()`——只服务一个类，
  放进共用夹具反而会让「谁在用这个接缝」看不出来）。
  **V3b-3 实测**：1414 行主代码（`VectorQaPairs` 1399 + `VectorQaMaths` 的 `sortValues` 15）
  配 **1124** 行测试（夹具 `VectorQaGolden` 1769 → **2137**（+368）、
  `VectorQaPairsTest` **756 行 / 19 方法**）= **0.79×**，是**七批里最低**的一次——
  H 段 **95 例**只用了 **8 个分组方法**（每组一份显式用例名清单，八份合起来恰好 95、不重不漏），
  另 **11 个** Java-only；夹具那 +368 行里主要是 **16 条机械抽取串的常量**与九个还原接缝
  （`pairRows()` / `evidences()` / `sharedRows()` / `looRows()` / `judged()` / `identified()` /
  `idAccuracy()` / `idTiers()` / `conflictTally()`），而**投影式入参**（纪律 ②）
  让每例的 `args` 只记 12 + 3 个键 ⇒ 语料字面量比 I 段更省。
  **V3b-4 实测**：1229 行主代码配 **968** 行测试（夹具 `VectorQaGolden` 2137 → **2469**（+332）、
  `VectorQaChecksRunTest` **564 行 / 20 方法**（7 个分组 + **13 个 Java-only**）、新增 `JsonPaths` **72 行**）
  = **0.79×**，与 V3b-3 持平、并列**八批里最低**——G 段 **32 例**只用 **7 个分组方法**
  （常量面 1 / `openMatrixWriter` 6 / 全量产物 5 / `pick` 投影 17 / `keys` 投影 1 / 自定义投影 2），
  而那 **13 个 Java-only** 钉的正是 golden **表达不了**的东西（矩阵文件的 BOM / CRLF / 表头逗号数、
  `rate` 是 `null` 而不是 `NaN`、`.tmp`→改名的原子性、`abort` 删临时文件）。
  夹具那 +332 行里主要是 **4 条新的机械抽取串**（`runChecks` 全函数体 288 行 + `openMatrixWriter`
  全函数体 + `SEVERITIES` / `SEVERITY_LABELS`）、`checksWithLimit` 的**降阈值副本**装载接缝，
  以及 **5 例反向验证补的语料**（C2–C5，见 §7.2）。
  **V3b-5 实测**：623 行主代码配 **843** 行测试（夹具 `VectorQaGolden` 2469 → **2566**（+97）、
  **新建** `VectorQaCsvExportTest` **746 行 / 21 方法**（13 个分组 + **8 个 Java-only**；
  ⚠ 其中 **10 行**是反向验证 E07 逼出来的 `countOf` 空串闸——见台账 **#257**；
  另 **8 行**是 M03 逼出来的「`DETAIL_COLUMNS` 里那 11 份副本也不可变」断言——见台账 **#256**））
  = **1.35×**，比 V3b-3 / V3b-4 的 0.79× 高一截（原因见上面那条结论）。
  夹具那 +97 行里主要是 **7 条新的机械抽取串常量**（`pct` / `directionText` / `conflictText` /
  `evidenceText` / `BY_ID_COLUMNS` / `DETAIL_COLUMNS` / `toCsv`）与 `csvexport` 段的
  **`[类型标签, 字面量]` 二元组还原缝**（`valueSpec` / `reviveValue` 的 Java 侧对应物）；
  ⚠ 测试类**没有**新增还原接缝到共用夹具里——K 段的行对象还原是**局部写在测试类**的
  （与 I 段同法，只服务一个类）。
  ⚠ 结论：**「一个顶层键一个测试类 + 显式用例名清单」这套口径的边际成本在下降**
  （V3a 2.03× → V3b-1 1.38× → V3b-2 1.17× → V3b-3 **0.79×** → V3b-4 **0.79×** → V3b-5 **1.35×**
  → **V4 1.37×** → **V5 1.44×** → **V6 1.29×**），⚠ **V6 是最后一批需要估的**——
  core 侧七个 Node 文件已全部清零，剩下的 `routes/vector-qa.js` 属 V7，按 **0.8–1.5×** 估就够了，
  不用再按 V1a 的 2.4× 估。
  ⚠ **V4 / V5 两轮都落在 1.35–1.45× 这个窄带里**，说明「一个顶层键一个测试类 + 显式用例名清单」
  的边际成本**已经不再下降**——降到底的是 V3b-3 / V3b-4 那种「一个分组方法拍一整段」的形态，
  而 J / E 两段的用例**彼此不共享还原接缝**（每例的 `args` 形状都不同），
  所以测试行数与 golden 例数**近似线性**。
  ⚠ **V3b-5 回升到 1.35×** 的原因与主代码同源：K 段 30 例里 **15 例是「一张表一例」**，
  每例都要在测试类里写一份**行对象还原接缝**（`nearestRows()` / `looRows()` / `pairsRows()` …），
  而 101 列的期望串只能整串写在语料里。
  **V4 实测**（⚠ 上一轮**漏记**，本轮按 §9 那行已登记的数字补算）：1013 行主代码配 **1392** 行测试
  （夹具 `VectorQaGolden` 2566 → **2757**（+191）、**新建** `VectorQaEvaluateTest` **1201 行 / 27 方法**
  = 15 分组 + **12 个 Java-only**）= **1.37×**。
  **V5 实测**：766 行主代码（`VectorQaEmbed` 517 + `VectorQaException` 135 + `VectorQaEmbeddingPort` 62
  + `VectorQaEmbeddingAdapter` 52）配 **1107** 行测试（夹具 `VectorQaGolden` 2757 → **2938**（+181）、
  **新建** `VectorQaEmbedTest` **926 行 / 6 个 `@Test` + 1 个 `@AfterAll` 覆盖守卫**
  = 6 分组 + **2 条 Java-only**）= **1.44×**，是**九批里最高**的一次。
  ⚠ 原因不是逻辑复杂（`embed.js` 只有 103 行代码），而是 **E 段的还原接缝最贵**：
  79 例每例都要在测试类里重建一份**假服务脚本**（`FakePort` 的 `{threw,value}` / `{threw,error}`
  两种 attempt）、一份**逐字节的断点文件种子**（`seed[{name,raw}]`）与一对**取消计数器**
  （`cancelAt` / `cancelTruthy`）⇒ 光是 `numToStr` / `attempt` / `errorShape` / `dumpPartial` /
  `runEmbedAll` / `runEmbedQueries` / `runEmbedQueriesWithCallProjection` / `runTwiceInSameDir` /
  `stripBuiltinErrorText` / `assertEmbedCase` **十个还原构件**就占了测试类的三分之一。
  ⚠ 夹具那 **+181** 行里主要是 **28 条新的机械抽取串常量**（`EMBED_*_SOURCE`）与
  `CASE_COUNTS` 的 `embed` 73→**79** / `TOTAL` 865→**871** 两处计数。
  **V6 实测**：**1169** 行主代码（core `VectorQaWorker` 321 + `VectorQaWorkerMain` 273
  + server `VectorQaWorkerLauncher` 95 + `ForkedJvmVectorQaWorker` 371 + `InProcessVectorQaWorker` 109）
  配 **1513** 行测试（夹具 `VectorQaGolden` 2938 → **3095**（+157）、
  **新建** `VectorQaWorkerTest` **931 行 / 10 个 `@Test`**（6 分组 + **4 条 Java-only**）、
  **新建** `VectorQaWorkerLauncherTest` **425 行 / 8 个 `@Test`**）= **1.29×**，
  比 V5 的 1.44× **低**——⚠ 原因不是 M 段更简单，而是**这一批的测试分到了两个模块**：
  core 那 931 行里 M 段 52 例的还原接缝（`layOut` / `observe` / `writeEntry`）与 V5 的 E 段同量级，
  但 server 那 425 行**几乎不碰语料**（命令行拼装、环境净化、两次真 fork 冒烟都是就地断言）
  ⇒ 分母（1169）里含了 575 行 server 代码，分子里对应的测试却很薄。
  ⚠ 夹具那 **+157** 行里主要是 **32 条新的机械抽取串常量**（`WORKER_*_SOURCE`）与
  `CASE_COUNTS` 新增 `worker: 52` / `TOTAL` 871→**923** 两处计数。
  ⚠ **全域测试/主代码比 V6 之后是 68851/69782 = 0.99×**（core **152** 文件 / **49473** 行
  + server **57** 文件 / **19378** 行），与 V3a–V5 那八轮持平（0.95–0.98×）。
  **V7 + V8 实测**（⚠ 两轮合并记账：V7 是移植、V8 是**纯验证批**）：主代码 **+4059** 行
  （**3757 行新写** = server 的 11 个类 3580 + core 的 `VectorQaDetailRows` 177；
  另 **128 行扩既有** = V7 把 V6 的三个 launcher 类各扩一点（+120）、V8 又给
  `InProcessVectorQaWorker` 修竞态时 +8 行注释）配 **+3603** 行测试
  （**新建 5 个文件**：`VectorQaRoutesGolden` **1745 行** + `VectorQaRouteSources` **793 行**
  + `VectorQaRoutesEndpointTest` **146 行 / 188 例** + `VectorQaControllerTest` **222 行 / 8 例**
  + core 的 `VectorQaDetailRowsTest` **428 行 / 9 例** = 3334 行，另 **269 行**是
  `ServerConfigurationWiringTest`（3 → 5 → **8** 例）与 `VectorQaWorkerLauncherTest`
  （8 → **10** 例）的增量）= **0.89×**，是 vector-qa 各批里**最低**的一次。
  ⚠ 原因与「主代码倍率最低」同源：**路由层没有数值口径要复刻**，而 L 段那 182 例是
  **脚本回放**（golden 里存的就是「一串 HTTP 调用 + 每次调用后的盘上与内存状态」）
  ⇒ 还原接缝**一次性建在夹具里**、每例只花一行 `assertCase(name)`，
  与 J / E 两段「**每例各写一套还原构件**」的形态正好相反。
  ⚠ 反过来说，**贵的是夹具本身**（1745 + 793 = **2538 行**，占这批测试增量的 **70%**）：
  时序归一（`fixedNow` / `fixedMillis`）、沙箱归一（任务 ID 里的时间戳要擦成占位）、
  盘上状态快照三件事都只能在夹具里做一次。
  ⚠ **全域测试/主代码比 V8 之后是 72454/73841 = 0.98×**（core **153** 文件 / **49901** 行
  + server **61** 文件 / **22553** 行）。
  **V8b 实测**：主代码 **+168** 行（server **+167** = `VectorQaJobRegistry` +67 /
  `VectorQaMaintenance` +92 / `ForkedJvmVectorQaWorker` +2 / `GraphBuilderServerConfiguration` +6；
  core **+1** = `VectorQaWorkerMain` 的注释）配 **+457** 行测试
  （新建 **1 个文件** `VectorQaMaintenanceTest` **443 行 / 9 例**，另 **14 行**是
  `ServerConfigurationWiringTest` 给那条装配用例补的 2 条断言，例数仍 **8**）
  = **2.72×**，⚠ 是 vector-qa 各批里**测试比主代码多得多**的一次
  （V3b-2 那次是 1.44×、V7+V8 是 0.89×）。原因很直白：关停面的**主代码只有两个方法**，
  而要钉的性质有九条（hook 的装/摘/线程名/非守护位、两路都取消、SIGTERM 就退且**等到盘上终态**、
  无视 SIGTERM 时**实测等满 5 s** 再升级、排队作业永不启动、向量化只置标志、两路撞车只取消一次、
  `stop()` → `start()` 重新装、无作业时静默且幂等）⇒ **每条性质各一例**，
  且四例要**真起子进程/真等 5 s**（不是纯函数断言）⇒ 夹具（`RecordingLauncher` / `FakeRun` /
  `BlockingEmbedding` / `CollectingLogs`）与主代码同量级。
  **V8d 实测**：主代码 **+136** 行（全在 server：新写 `VectorQaOptionsFilter` **108** +
  `VectorQaController` **+5** + `GraphBuilderServerConfiguration` **+23**）配 **+342** 行测试
  （新建 **1 个文件** `VectorQaOptionsFilterTest` **310 行 / 9 例**，另 **+24 行**是
  `VectorQaControllerMappingTest` 341 → **365**（补 `HttpOptionsHandler` 那条断言与 V8d 的类注释段）、
  **+8 行**是 `ServerConfigurationWiringTest`（六个 Bean → **七个**，例数仍 **8**））
  = **2.51×**，与 V8b 那次（2.72×）同型：**主代码只有一个类**，而要钉的性质有九条
  （前缀内四发的 204 + 头序 + 空体 + 无 `Content-Type` + 不再往 chain 走、真预检同形、
  六种别的方法放行、前缀外五发放行 + 边界直断、router 不管时交回宿主、1MB 体不缓冲、
  真 `DispatcherServlet` 的两侧对照、第 27 个 `@Bean` 的装配面）⇒ **每条性质各一例**，
  且两例要**真起 `DispatcherServlet`**（不是纯函数断言）⇒ 夹具与主代码同量级。
  ⚠ **全域测试/主代码比 V8h 之后是 74264/74580 = 1.00×**（core **153** 文件 / **49901** 行
  + server **66** 文件 / **24363** 行；⚠ V8c 只动测试侧：+1 文件 / +341 行；
  V8d 是主代码 +1 文件 / +136 行、测试 +1 文件 / +342 行；
  V8e 是主代码 +1 文件 / +209 行、测试 +2 文件 / +471 行 ⇒ **这一批第一次把比值顶到 1.00×**：
  两条根因都要探针，而探针的结论只能靠「搭一层真容器对象 / 真 logback appender」的夹具钉住；
  ⚠ **V8f 是主代码 +73 行、测试 +98 行、两边都零新文件** ⇒ 比值仍 **1.00×**：
  两颗新钉要搭 `CyclicBarrier` + `ignoreSigterm` 的确定性交错夹具，与主代码那 63 行认领逻辑同量级；
  ⚠ **V8g 是主代码 +15 行、测试 +39 行、两边都零新文件** ⇒ 比值仍 **1.00×**：
  那颗新钉只有一个 `signalDelayMillis` 延时旋钮 + 三条断言，与主代码那 15 行重锁同量级；
  ⚠ **V8h 是主代码 +123 行、测试 +62 行、两边都零新文件** ⇒ 比值从 1.00× 微降到 **1.00×**
  （74264/74580 = 0.9958，与 V8g 的 74202/74457 = 0.9966 同一个取整档）：
  主代码那 123 行里**真正的代码只有三个方法 + 两个字段 + 一个常量**（其余全是契约注释），
  而新钉只需一个 `logDelayMillis` 旋钮 + 一个 `enteredShutdownLine` 闩 + 四条断言 ⇒ 两边仍同量级）。
- 对拍脚本 ~~≈ 2500–3500 行~~（当前 `dump-vectorqa.js` 已 **10374** 行，V3a +453、V3b-1 +583、
  V3b-2 +576、V3b-3 +930、V3b-4 +447、V3b-5 +399、**V4 +871**、**V5 +1099**、**V6 +553**、
  **V7 +2733**（⚠ 是十二批里**最多**的一次：L 段要把 19 个端点的「调用脚本 + 盘上状态」全拍下来，
  还要新造 3 个 `vq-routes*` 夹具、新开 `--routes-out` 那第三份产物）；**V8 +0**（纯验证批）
  ⇒ 已**远超**区间上沿；⚠ **V6 那 +553 行是十一批里最少的一次**，因为 M 段**没有新机制要发明**：
  四个进程级钉子全是「把已有的全局换成可注入的参数」（`process.pid` → 常量、`process.send` →
  临时装上、`writeJsonAtomic` → monkeypatch、`Date.now()` → `FixedDate`），
  而 E 段那套 `emNums` / `emBuildSeed` / `attempt` 保形编码 V5 已经建好、M 段直接复用；
  新增的只有 `wkObserve`（20 键投影）+ `wkList` / `wkDetailLines` / `wkLineCount` 三个盘上清点函数
  + 52 例的语料表；
  ⚠ **V5 那 +1099 行里也有一套新机制**：E 段的入参要能把「**一个会抛错 / 会被取消 / 会返回假向量的
  嵌入服务**」序列化进 golden ⇒ 新增 `emNums`（数字→字符串的**保形**编码，⚠ 参与 JS 真值判定的值
  **绝不能**过它，见生成器纪律 ③）、`emBuildSeed`（断点文件的逐字节种子，带 `seedHashUpper` 旗标）、
  `attempt` / `errorShape` / `dumpPartial` 四个还原侧构件，以及 `embedCopy`
  （把 `require('./checks')` / `require('./evaluate')` 改指**带 `__private` 的副本**，
  与 V3b-4 的 `checksWithLimit`、V4 的 `evaluateCopy` 同法）；
  ⚠ E 段每例都要**真写盘**（`embed-partial/seg-XXXX.json`）⇒ 一例一个 `sandbox(label)`；⚠ V3b-4 那 +447 行里绝大部分是
  G 段的 **32 例语料字面量**、`checksWithLimit` 的**降阈值副本**（把 `checks.js` 复制一份、
  只换 `const EXACT_PAIR_LIMIT` 再 require，§12 R3 的唯一出口）与 C2–C5 四份小语料，不是新机制；
  ⚠ **V3b-5 那 +399 行里有一套新机制**：K 段的值一律编成 `[类型标签, 字面量]` **二元组**
  （公共的 `valueSpec` / `reviveValue`），因为 CSV 路径上 `undefined` / `null` / `''` / `0` / `'0'` /
  `-0` / `NaN` 这**七个值会撞车**（`JSON.stringify` 把 `undefined` 的键整个丢掉、把 `-0` 写成 `0`）
  ⇒ 见 `03-parity-testing.md` §3.35 与生成器纪律 **14**），
  golden JSON ~~≈ 400–900KB~~（当前 **1743187 + 28940 + 471825 = 2243952 字节 ≈ 2.14MB** /
  **923 + 40 + 182 = 1145** 例，⚠ core 那份已**超出**区间上沿；
  分成**三份文件**：core 的 `vectorqa-golden.json`、server 的 `vectorqa-workbook-golden.json`
  与 server 的 `vectorqa-routes-golden.json`（**V7 新增**，`--routes-out`））。
  ⚠ 另有 **35 个二进制夹具 / 841371 字节 ≈ 822KB**（14 个 `sample*` 来自 2D-2 的
  `build-binary-fixtures.js` + 18 个 `vq-*` 由同一个脚本的 V2b 追加段生成
  + **3 个 `vq-routes*`** 由 **V7** 追加段生成，只被 L 段读）。
- 文档：**新增本文（≈600 行）** + 6 份既有文档的同步增量（≈300–400 行）。

### 8.2 逐文件难度矩阵

| Node 文件 | 行 | Java 目标 | 预计 Java 行 | 难度 | 主要风险 |
| --- | --- | --- | --- | --- | --- |
| `checks.js` | 1061 | **✅ V3a 已落地数值核**：`VectorQaMaths`(384) + `VectorQaDataset`(188) = **572 行**；**✅ V3b-1 已落地前置纯函数**：`VectorQaEquivalence`(370) + `VectorQaRunParams`(327) + `VectorQaChecks`(363，⚠ 只有排序判定那半边) = **1060 行**；**✅ V3b-2 已落地文本体检**：`VectorQaTextChecks`(420) = **420 行**（另加**不属于本文件**的共享工具类 `core/json/JsObjectKeys` 118 行）；**✅ V3b-3 已落地易混淆 ID 对与判定汇总**：`VectorQaPairs`(1399) = **1399 行**（另把 `VectorQaMaths` 的排序核提成**公共** `sortValues(double[])`，384 → **399**）；**✅ V3b-4 已落地库内质检主体**：`VectorQaChecks` 363 → **1390** + **新建** `VectorQaMatrixWriter` **157** + **新建** `VectorQaCsvExport` **45**（只装 `csvCell`）= **1597 行**；**✅ V3b-5 已落地 CSV 导出面**：`VectorQaCsvExport` 45 → **668**（`toCsv` / `DETAIL_COLUMNS` **11 张表 / 101 列** / `BY_ID_COLUMNS` **10 列** / `pct` / `directionText` / `conflictText` / `evidenceText` + `Column` record）= **623 行新写** ⇒ **`checks.js` 到此整文件清零**（账面余额的据实修正见 §8.1） | ≈ 3000 → **实测已落地 5801**（⚠ **已超原估**；**余下 0 行**） | ★★★★★ | 数值口径（§6 的 1–7 / 9）✅ **V3a + V3b-1 已全部钉住**（F 段 55 例 + G0 段 159 例 + 反向验证 46 + 93 处，见 §6 与 #234–#244），**第 18 条参数归一也已落地**（V3b-2 的 I 段 57 例又**顺带**钉了一次：`args` 里只出现原始 `config` 与 `raw`，两侧都在现场归一）；⚠ **V3b-2 新撞的一类风险已收在 `JsObjectKeys` 里**：`summary.fieldMissing` / `summary.textCountByKind` 的键来自**用户数据**（列名 / kind）⇒ JS 的 own-property 序（整数样键提前 + 数值升序）第一次成为契约（台账 **#236** 的纪律 12 只管住了语料侧）；✅ **十项明细的键序已由 V3b-4 的 G 段 32 例逐字钉住**（`summary.pairs` 的 `ids` 恒在最前、`looColumns[]` 17 键里 `summarizeJudged` 展开夹在中间、`outliers[]` 的三个派生键恒在最后 ⇒ 中间态 `OutlierDraft`）；✅ **30M 降级分支已真跑**（生成器复制一份 `checks.js`、只把阈值换成 **3** 后 require 副本 ⇒ `checksWithLimit` 例走 `runChecks` 的五参重载，红线**第 8 条**与 §12 **R3** 双双翻 ✅）；✅ **CSV 导出的十一张列定义表 / 101 列已由 V3b-5 的 K 段 30 例逐列钉住**（`DETAIL_COLUMNS` / `BY_ID_COLUMNS` 的 getter 拼接、`looById` 的展开、`evidence.slice(0,3)` 的截断都进了 golden；⚠ 「十张」是把 `BY_ID_COLUMNS` 的 **10 列**混成了表数，见台账 **#254**）；余下风险只剩**矩阵生成条件的三值逻辑**（`existsSync(matrix) \|\| excluded.size ? null : matrix`，属 **V7**） |
| `routes/vector-qa.js` | 998 | `VectorQaController` + `VectorQaService` + `VectorQaJobRegistry` + 两个 Runner + `Maintenance` + `BodyLimitFilter` | ≈ 2400 | ★★★★☆ | 队列/取消/删除/恢复的状态机、`RAW` 下载通道、20MB 上限、`prune` 的惰性触发点 |
| `texts.js` | 315 | `VectorQaTexts` + `VectorQaConfig` | ≈ 800 | ★★★☆☆ | `splitCell` 的分隔符口径、`extractTexts` 的去重与 `fields` 归属、中文列名 |
| `store.js` | 257 | `VectorQaStore` + `VectorQaIds` + `VectorQaVectors` + `VectorQaJsonl` | ≈ 750 | ★★★☆☆ | f32 端序、`renameWithRetry`、`localeCompare` 排序（用既有 `JsCollations`）、TTL 边界 |
| `evaluate.js` | 172 | `VectorQaEvaluate` | ~~≈ 450~~ → **实测 1013**（**≈6.3×**） | ★★★☆☆（✅ **V4 已交付**） | `expected_ids` 切分与未知 ID 处理、`rejectionSweep` 的阈值扫描。⚠ 原估偏低一倍多：漏算了**十个 record 的 `toJson()` 逐键 put**（`summary` 21 键 / `EvalRow` 21 键）与 evaluate 自己那张 `DETAIL_COLUMNS`（3 张表 / 35 列） |
| `embed.js` | 134 | **✅ V5 已落地**：`VectorQaEmbed`(517) + `VectorQaException`(135) + `VectorQaEmbeddingPort`(62) + `VectorQaEmbeddingAdapter`(52) = **766 行** | ~~≈ 380~~ → **实测 766**（**≈5.7×**） | ★★☆☆☆（✅ **V5 已交付**） | 断点段的 hash 口径（`segmentHash`）、抽检多发一次请求的顺序。⚠ 原估偏低一倍：漏算了**三个原计划里没有的类**（异常类 + 端口 + 适配器 **249 行**）与 `embedAll` / `embedQueries` **两个入口各自的一份维度守卫**（后者多出 `model` 为空 / `expectedDim` 为 `0` / `undefined` / `null` 四个跳过分支） |
| `worker.js` | 105 | **✅ V6 已落地**：core `VectorQaWorker`(321) + `VectorQaWorkerMain`(273)；server `VectorQaWorkerLauncher`(95) + `ForkedJvmVectorQaWorker`(371) + `InProcessVectorQaWorker`(109) = **1169 行**（⚠ **V8b 之后的现值**：core 321 + **274** = **595**、server **148** + **418** + **139** = **705** ⇒ 合计 **1300 行 ≈12.4×**） | ≈ 500 → **实测 1169**（**≈11.1×**） | ★★★★☆（✅ **V6 已交付**） | fork 的 classpath（fat jar 场景）、进度协议、SIGTERM/SIGKILL、父死子亡。⚠ 原估偏低一倍多，原因不是逻辑复杂（85 行代码）而是**Node 侧那 105 行里一行进程管理代码都没有**——`spawn` 那半在 `routes/vector-qa.js` 里，而 Java 侧的 SPI + 两个实现必须**在 V6 就建好**（M 段语料要靠 `InProcessVectorQaWorker` 才拍得出来）⇒ 那部分工作量**从 V7b 提前到了 V6**。⚠ 四处实测偏差见 §5 D1 的表注与台账 **#263** / **#265** |
| `workbook.js` | 37 | **CSV 通道 ✅ V2a**：`VectorQaCsv` + `VectorQaWorkbook` + `VectorQaTextFormatException` + `core/text/JsUtf8`（**实测 881 行**，原估 550 偏低 ⇒ 语义在 xlsx.js 里，行数不反映工作量）；**xlsx 通道 ✅ V2b**：`WorkbookReader`(42) + `PoiWorkbookReader`(92) + `WorkbookReaderConfiguration`(41) + `VectorQaBinaryFormats`(200) + `JsNumberNode`(142)，另从 `PoiXlsxTextExtractor` 提出 `SheetJsCell`(219) / `SheetJsRange`(150) / `SheetJsGrid`(172)（**实测净增 675 行**，其中 541 行是提取、517 行新写） | ≈ 550 → ~~≈ 1100~~ → **实测 1556**（881 + 675） | ★★★★★ | SheetJS 的 `!ref` 范围、`defval` 语义、**四层首字节分发**、~~`raw:true` 让 SSF 整段短路~~ → **两条通道 SSF 都不参与**（#229）；⚠ V2b 另撞两个原估没有的坑：**`<dimension>` 要冒号 + 50 字符窗口 + 有效性检查**（#232）、**数字要 JS 字面量写法**（`JsNumberNode`） |
| **合计** | **3079** | **≈ 30 → 33 个类 ⇒ ✅ 实测 53 个**（V1a/V1b/V2a/V2b/V3a/V3b-1/V3b-2/V3b-3/V3b-4/V3b-5/V4/V5/V6/**V7**/**V8d**/**V8e**/**V8f**/**V8g**/**V8h** 已落地 **53** 个（core **31** + server **22**）+ 扩 **3** 个；⚠ 其中 `VectorQaEquivalence` / `VectorQaRunParams` / `VectorQaMatrixWriter` / `JsObjectKeys` / `VectorQaException` / `VectorQaEmbeddingPort` / `VectorQaEmbeddingAdapter` **七个**是**原计划里没有的**；⚠ **V3b-5 零新类**，只把 `VectorQaCsvExport` 从 45 行扩到 **668** 行；⚠ **V4 新增 1 个主类** `VectorQaEvaluate`（**1013 行**）；⚠ **V5 新增 4 个主类**（**766 行**，其中 `VectorQaEmbed` **517**）；⚠ **V6 新增 core 2 个 + server 3 个主类**（**1169 行**，其中 `ForkedJvmVectorQaWorker` **371**）；⚠ **V7 新增 server 11 个 + core 1 个主类**（**3757 行**，其中 `VectorQaService` **1380** / `VectorQaJobRegistry` **1135**）；⚠ **V8 零新类**，只给 `VectorQaDetailRows` 抽了个包内 seam、给 `InProcessVectorQaWorker` 修了 `alive()` 竞态 ⇒ 两处各 **+8 行注释**；⚠ **V8b 也零新类**：`VectorQaJobRegistry` 1135 → **1202**（加 `cancelAllInFlight()`）、`VectorQaMaintenance` 86 → **178**（装/摘 shutdown hook）、`ForkedJvmVectorQaWorker` **+2** 与 core 的 `VectorQaWorkerMain` **+1** 都是注释、`GraphBuilderServerConfiguration` **+6** ⇒ **主代码 +168 行对应 0 行 Node**；⚠ **V8c 也零新类**：只把 `VectorQaController` 从 **104** 改到 **119**（一行注解 + 15 行警示注释）⇒ **主代码 +15 行对应 0 行 Node**；⚠ **V8d 新增 1 个主类** `server/web/VectorQaOptionsFilter`（**108 行**）+ `VectorQaController` **119 → 124**（抽出 `urlOf`）+ `GraphBuilderServerConfiguration` **+23**（第 27 个 `@Bean`）⇒ **主代码 +136 行对应 0 行 Node**（那三条 CORS 头 Node 侧**有**对位物、早在 V7 就移植进 `VectorQaRouter` 了，V8d 补的是「**谁在哪一层答这一发**」——那一层 Node 侧没有对位物）；⚠ **V8e 新增 1 个主类** `server/web/ContentTypeWriter`（**155 行**）+ `VectorQaController` **124 → 139** + `VectorQaLogSink` **60 → 84** ⇒ **主代码 +194 行对应 0 行 Node**（`Content-Type` 的字面量与那行关停日志文案 Node 侧**都有**对位物、早在 golden 里，V8e 补的是「**谁在哪一层把它写出去**」与「**关停时刻哪个日志门面还活着**」——那两面 Node 侧没有对位物）；⚠ 另有 org-graph 侧 `AuditStreamController` **135 → 143**（SSE 的同族 bug 一并修掉）与 `GraphBuilderToolsController` **+9**（纯 javadoc 纠正）**不计入 vector-qa** ⇒ server 主代码本批共 **+209 行**；⚠ **V8f 也零新类、零新 `@Bean`、零改 `pom.xml`**：`VectorQaJobRegistry` **1202 → 1265**（`cancelAllInFlight()` 的**逐 job 认领** + `releaseClaims`）、`VectorQaMaintenance` **178 → 188**（两处「天然幂等」的假 javadoc 据实纠正）⇒ **主代码 +73 行对应 0 行 Node**（Node 只有一个 `pruneTimer`、**没有两条关停路径**，`cancelAllInFlight()` 本身就是 Java 独有的 ⇒ 它的**并发互斥**更没有对位物）；⚠ **V8g 也零新类、零新 `@Bean`、零改 `pom.xml`**：只有 `VectorQaJobRegistry` **1265 → 1280**（把「认领」与「逐个取消」并进**同一次** `synchronized (lock)`；⚠ `await(active.exited, …)` 与升级 SIGKILL **刻意留在锁外**，挪进去就是**自锁**）⇒ **主代码 +15 行对应 0 行 Node**（Node 是单线程 ⇒ 那个取消循环**天生原子**，压根没有「waiter 清掉活跃位后 `pumpRuns()` 自己往前走」这回事 ⇒ 这一面**零 golden 覆盖**）；⚠ **V8h 也零新类、零新 `@Bean`、零改 `pom.xml`**：`VectorQaMaintenance` **188 → 296**（「**关停轮次闩**」：`roundLock` + `roundLatch` + `enterRound`/`exitRound` + 上界常量 `ROUND_JOIN_MILLIS`）、`VectorQaLogSink` **84 → 99**（据实补上「SLF4J 也**不**保证接收方还活着」那条边界）⇒ **主代码 +123 行对应 0 行 Node**（Node 单线程 + `console.log` **天生直达 stdout**，既没有「两条关停路径」、也没有「框架会在关上下文之后把日志系统停掉」这回事 ⇒ 这一面**零 golden 覆盖**；⚠ `VectorQaJobRegistry` **一行未改**（md5 仍 `e5edf72c…`）） | **≈ 8800 → ≈ 9400 → ≈ 10900 → ≈ 11100 → ≈ 11600 → ≈ 12400 → ≈ 12700 → ≈ 13000 → ≈ 13200 → ✅ 实测已落地 17098 行 / 53 个类 ≈ 5.6×**（core **11405** = `core/vectorqa` **28** 个类 **11022** + `JsUtf8` 123 + `JsNumberNode` 142 + `JsObjectKeys` 118；server **5693** = V2b 的 **6** 个 **716** + V6 的 **3** 个 **705** + V7 起始那一批的 **13** 个 **4272**（⚠ **V8d 起是 12 个 3867**、**V8e 起是 13 个 4061**、**V8f 起是 13 个 4134**、**V8g 起是 13 个 4149**、**V8h 起是 13 个 4272**：11 个 **3759** + `VectorQaOptionsFilter` **108** + `ContentTypeWriter` **155**，再摊上 `VectorQaController` 的 **+15**、`VectorQaLogSink` 的 **+24**、**V8f 的 `VectorQaJobRegistry` +63 / `VectorQaMaintenance` +10**、**V8g 的 `VectorQaJobRegistry` +15** 与 **V8h 的 `VectorQaMaintenance` +108 / `VectorQaLogSink` +15**）；⚠ 三组都是 **V8h 之后**的实测值，`716 + 705 + 4272 = 5693`、`11405 + 5693 = 17098` 都真加过一遍） | — | — |

### 8.3 人日估算

| 任务 | 人日 | 说明 |
| --- | --- | --- |
| V0 契约冻结 + 方案评审 | 1.5 | 把 §3 落成 `02-api-contract.md` §7；前端 **39** 个 interface 逐条核对（核对出 10 条「键存在性」规则，§3.4） |
| V1 core 地基（store/ids/vectors/jsonl/texts） | 4 | 纯函数为主，先建 golden A/D 段 |
| V2a workbook 的 **CSV 通道**（✅ **已交付**） | ~~2~~ → **实测 ≈3** | 原以为「37 行的 CSV 解析」，实际要逐层复刻 SheetJS 的四层分发（87 例 golden + 46 处反向验证） |
| V2b workbook SPI（xlsx AOA）（✅ **已交付**） | ~~3~~ → **实测 ≈2.5** | 含 `SheetJsGrid` 提取（**拆成 3 个类**）与 2D-2 golden 的回归保护（md5 逐字节未变）。⚠ 比原估**省**在两处：① POI 白拿了 zip 解包与 BIFF8 解析，只需复刻 `make_json_row` 的四分支；② `SheetJsRange.resolve` 2D-2 已建好、语义正好对得上。⚠ 比原估**多**在三处：`VectorQaBinaryFormats`（首字节 buffer 支，原估没算）、`JsNumberNode`（JS 数字字面量，原估没算）、以及 #232 那三段 `dim*` 源码抽取 + Java-only 的 6 例穷举表。**原估「没有 `raw:true`」这句本身是错的**（#229：两个调用都不传 `raw`） |
| **V3a** checks 数值核（✅ **已交付**） | ~~3~~ → **实测 ≈2** | 原估「先做 F 段数值面对拍」那半件事。⚠ 比原估**省**在三处：① 数值面是**纯函数**，没有 IO / 文件层要还原（V1a 那类开销为零）；② numpy 口径的分位数与直方图**一次就对齐**（`quantile` 的线性插值、`makeFineHistogram` 的右开分箱都没返工）；③ 不新增生成器、不新增依赖、不动 server。⚠ 比原估**多**在两处：F 段例数 40 → **55**，以及 `describeToJson` 与 `Stats.toJson()` **两套形状**（golden 全字符串含 `count`、API 是 JSON 数字 + NaN/Inf→`null`）必须分开实现 |
| **V3b-1** checks 的前置纯函数（等价 ID / 运行参数 / 排序判定）（✅ **已交付**） | **实测 ≈1.5** | 原 V3b 六个人日里的**第一块**。⚠ 比原估**省**在三处：① 三组函数**都不碰数据集**（不需要 `ds` / 向量 / IO），语料是**纯入参** ⇒ 生成器不用造工作簿；② 159 例走「一个 `@Test` 跑完整段」的口径 ⇒ 只有 **32 个方法**；③ 反向验证 **93 处一次跑完**（≈17 s/条，26 分钟）。⚠ 但**多花**在两处：`knownIds` 的三态与 `-0` 入参各要一个新哨兵（#237 / #238 / #241），以及 2 处语料缺口 + 2 条坏变异体的定性与重跑（#242–#244） |
| **V3b-2** checks 的文本体检（✅ **已交付**） | **实测 ≈1** | 原 V3b 余额里的第一块。⚠ 比原估**省**在三处：① 只有 **78 行 Node**（`textChecks` + `PLACEHOLDER_RE`），三个循环、无 IO、无第三方语义；② I 段 **57 例**只用 **5 个分组方法** + 8 个 Java-only（13 个方法 / 632 行测试，是六批里测试倍率最低的 **1.17×**）；③ 入参还原接缝**局部写在测试类里**，共用夹具只 +125 行。⚠ 但**多出一笔一次性开销**：为它新建了共享工具类 `core/json/JsObjectKeys`（118 行，JS 的 own-property 键序），V3b-3 / V3b-5 会直接复用 |
| **V3b-3** checks 的易混淆 ID 对与判定汇总（✅ **已交付**） | **实测 ≈1.5** | 原 V3b 余额里的第二块（**≈237 行 Node**：`buildPairs` 138 行 + 六个汇总函数 + 九组常量）。⚠ 比原估**省**在三处：① 七个函数**全是纯函数**，语料是纯入参、不需要造数据集；② H 段 **95 例**只用 **8 个分组方法** + 11 个 Java-only（19 个方法 / 756 行测试，测试倍率 **0.54×**，是七批里最低的）；③ **没用 `JsObjectKeys`**（§4.2 曾预期复用）⇒ 少一处跨域改动。⚠ 但**多出**三处：① **1399 行**里有 **14 个 record**，每个都要手写 `toJson()` 把键序钉成 Node 字面量序；② 三处 JS 语义缝（`jsOr` 的四级真值链、`jsNumCompare` 的 `NaN`/`±0` 当 0、`nullLast` 的布尔相减）不能直接用 `Comparator`；③ **反向验证补了 9 例语料**（第一轮 96 处只 83 RED）⇒ golden 重算 + 计数三连改。⚠ 顺手修掉一处**真实移植缺陷**：`ConflictTally` 的 `count` 初值写成 1 而循环又无条件自增 ⇒ 每种冲突组合**整体多 1**（台账 **#250**） |
| **V3b-4** checks 的库内质检主体（十项明细 + 相似度矩阵）（✅ **已交付**） | **实测 ≈1.5** | 原 V3b-4…V3b-5 那 **2** 人日里的第一块（**≈300 行 Node**：`runChecks` **288 行全函数体** + `openMatrixWriter` + `csvCell` + `SEVERITIES` / `SEVERITY_LABELS`）。⚠ 比原估**省**在三处：① `runChecks` **只写编排层**，数值核 / ID 对 / 等价组 / 文本体检全由 F / G0 / H / I 四段已落地的类承接 ⇒ 膨胀比 **≈4.1×**，是 V3b 五批里最低；② G 段 **32 例**只用 **7 个分组方法**（20 个方法 / 968 行测试，倍率 **0.79×**，与 V3b-3 并列最低）；③ **零新增依赖、第五次连续纯 core**，宿主无需注册任何 SPI/Bean。⚠ 但**多出**三处：① **两个新类**干的都是 golden **抓不到写盘字节**的活（`VectorQaMatrixWriter` 的 BOM / CRLF / 表头逗号数 / `toFixed(6)` / `.tmp`→改名 ⇒ 台账 **#252**）；② **21 个 record** 的键序 Javadoc；③ **反向验证 74 处第一轮只 61 RED**（13 GREEN ⇒ 4 条等价证明 + 5 例补语料 C2–C5 + 1 条 Java-only，见 **#253**）。⚠ 顺手**关掉红线第 8 条与 §12 的 R3** |
| **V3b-5** checks 的 CSV 导出（✅ **已交付**） | **实测 ≈0.5**（原估 0.5，**唯一一次估准的批次**） | V3b-4 之后的余额（**只有 52 行 Node**，`:975–:1026`）：`toCsv` / `DETAIL_COLUMNS`（**11 张表 / 101 列**）/ `BY_ID_COLUMNS`（**10 列**）/ `pct` / `directionText` / `conflictText` / `evidenceText` + golden **K** 段（~~≈30~~ → **实测 30 例**）。⚠ 导出类**必须叫 `VectorQaCsvExport`**（`VectorQaCsv` 已被 V2a 占用、语义相反），V3b-4 已先把 `csvCell` 装进去 ⇒ 本批**零新类 · 零新依赖 · 第六次连续纯 core**。⚠ 原估之所以**估准**：省在**没有一条新机制要发明**（`JsObjectKeys` 实测**不需要**——11 张表的键全来自**常量表**，`DETAIL_COLUMNS` 用 `LinkedHashMap` 保键序就够），多花的是 **101 列的列序与中文表头全是契约** ⇒ K 段要 **15 例「一张表一例」**、主代码 **623 行新写 / ≈12.0×**（本工程**分母有意义**的批次里最高，见 §8.1） |
| **V4** evaluate + rejectionSweep（✅ **已交付**） | **实测 ≈1**（原估 2） | 依赖 V3 的数据集与判定。⚠ 比原估**省**在三处：① `runEvaluate` **不自己算余弦**，全部委托 V3a/V3b-1 已落地的 `VectorQaMaths` / `VectorQaChecks`（`rankIds` / `judge` / `topList` / `describeValues` / `round4`）与 V3b-3 的 `summarizeJudged` / `byIdAccuracy`；② 判定汇总的两个函数**一行没重写**（`EvalRow` 直接实现 V3b-3 的 `Judged` 接口）；③ CSV 导出**复用** V3b-5 的 `toCsv` 与 `BY_ID_COLUMNS` ⇒ 只写 35 列的列定义。⚠ **多花**在 `parseTestset` 的**告警文案拼装**（未知 ID 的 20 条截断 + 中文顿号连接 + `（只含这些 ID 的样本记为无法评测）`后缀）与 `Testset` / `EvalRow` 的**键存在性**（负样本 17 键 vs 正样本 21 键）上 |
| **V5** embed 分段 / 断点 / 一致性抽检（✅ **已交付**） | ~~2.5~~ → **实测 ≈1.5** | 依赖既有 `EmbeddingService`，主要是适配。⚠ 比原估**省**在三处：① `embedAll` **不自己算向量**，全部委托既有 `EmbeddingService`（经 `VectorQaEmbeddingPort`）⇒ 只写**编排**；② 断点文件的落盘**复用** V1a 已落地的 `VectorQaStore.writeJsonAtomic` 与 `partialDir`（⇒ 本轮**删掉**了 `VectorQaEmbed` 里那个与 `partialDir` 重复的死常量 `PARTIAL_DIR_NAME`）；③ 五个错误码集中在一处 `VectorQaException`，`embedAll` / `embedQueries` 两个入口共用。⚠ **多花**在两处：`segmentHash` 的**空值口径**（`model` 为 null 时 JS 的字符串拼接折成字面量 `"null"` 而**不是** `"undefined"`；`texts` 里的 null 按 `Array.prototype.join` 折成**空串**）与 `meta` 的**十键键序**；⚠ 还有一笔**原计划压根没有的开销**：为了 E 段语料能注入假服务，**必须先把 `EmbeddingService` 抽成接口**（`VectorQaEmbeddingPort` + `VectorQaEmbeddingAdapter` **114 行**）——「只写适配层，不动内核」这句话低估了它 |
| **V6** worker + launcher SPI（fork JVM）（✅ **已交付**） | ~~4~~ → **实测 ≈2** | 含 fat jar 场景的真机冒烟（OQ-1 ✅ 已实测四种形态）。⚠ 比原估**省**在三处：① `main(dir, runId)` **不自己算任何东西**，全部委托 V3a/V3b-1/V3b-4 的 `VectorQaDataset` / `VectorQaRunParams` / `VectorQaChecks` 与 V4 的 `VectorQaEvaluate` ⇒ 只写**编排**；② 十一张明细表的落盘**复用** V1a 的 `VectorQaJsonl` 与 `VectorQaStore`；③ fat jar **不需要改 pom**（`PropertiesLauncher.class` 随默认 `JarLauncher` 布局自带）。⚠ **多花**在两处：`ParentRef` 的 **reparent 陷阱**（反向验证逼出的真修，见 #263）与 `springBootFatJar` 的**三条判据**（只看「单个 jar」会被 surefire 的 booter jar 骗过，见 #265） |
| **V7** routes 19 端点 + 队列/取消/删除/prune/reconcile（✅ **已交付**，V7a 与 V7b 合并成一轮） | ~~6~~ → **实测 ≈3** | 依赖 V1–V6 全部 ✅。⚠ 比原估**省**在三处：① V6 已经把 `VectorQaWorkerLauncher` SPI 与两个实现建好了（原计划那部分工作量记在 V7b）；② 19 个端点的**业务半**大半是「调既有 core 纯函数 + 拼响应壳」，真正的新逻辑只有队列与 reconcile；③ 对拍是**脚本回放**（golden 里存的是「一串 HTTP 调用 + 每次调用后的盘上与内存状态」），Java 侧不需要为每个端点写断言。⚠ 但**多花**在夹具上：`VectorQaRoutesGolden` **1745 行**里有一半是「Node 的 `setImmediate` 两级延迟怎么在 Java 侧近似」（取舍 ③④，见 `03-parity-testing.md` §3.39） |
| ~~V8 golden 设施 + 语料（十三段）~~ **已并入各批** | ~~5~~ → **0** | ⚠ 这一行**从 V1a 起就被逐批吸收掉了**：golden 设施（生成器 + `verify-goldens.sh` 那一条 + 三份产物）与十三段语料是**每批各自交付**的，不存在独立的「V8 golden 批」⇒ 本轮据实划掉。任务计划表里的 **V8** 实际内容是 §9 那行「反向验证 ≥60 处 + 夹具补全」 |
| **V8**（本表原写作 V9）反向验证 ≥60 处 + 补夹具（✅ **已交付**） | ~~4~~ → **实测 ≈1.5** | 按既有纪律：GREEN 必须给判据。⚠ 比原估省在**五批积累下来的 harness 已经成型**（`mutv8.py` 直接抄 `mutv6b.py` 的骨架，只换了模块表与 92 条锚点），且 L 段那 182 例是**脚本回放** ⇒ 一处变异往往一次打死十几例、定位很快 |
| **V8b** 父进程关停面（shutdown hook + `cancelAllInFlight()`）（✅ **已交付**） | **原估 0**（本批不在原计划里）→ **实测 ≈1** | V7/V8 收尾时从遗留清单里**捞出来**的一批：`docs/05` §5 D1 那条「父死子亡双保险」在 V6 只交付了 worker 侧那一重，父进程侧一直记着「归 V7b」而 V7 实测没做。⚠ 工作量不在代码（主代码只 **+168** 行）而在**验证**：关停面**没有 golden**（Node 侧没有对位物）⇒ 九条性质只能各写一例 Java-only 单测（**+457** 行，其中四例要**真起子进程 / 真等 5 s**），再配 **17 处**反向变异；顺带撞出一条与 V8 `alive()` 同族的**竞态**（判据要挂 `exited` 闩、不能挂 `finished` 标志）与**第五次 harness 事故**（改完被扫源文件忘了刷新备份） |
| **V8c** Spring 注册路径面（修双前缀 bug + 钉注册面）（✅ **已交付**） | **原估 0**（本批不在原计划里）→ **实测 ≈0.5** | **V9 宿主机冒烟第①步撞出来的第一条真 bug**：V7 把 `dispatch` 的方法级 `@RequestMapping` 写成绝对前缀，与类级**拼接**成 `/api/vector-qa/api/vector-qa/**` ⇒ **19 个端点全部 404**。⚠ 代码侧**极小**（主代码只改**一行注解** + 15 行警示注释）但**定位成本不低**：故障现场是 `ORG_GRAPH_ROUTE_NOT_FOUND`（全工程唯一的 404 壳），看着像「网关分流错了 / 前缀被别的控制器吃了」，要靠「打**双前缀**反而能命中」这条反证才锁定根因。⚠ 真正的成本在**补测试面**：既有 **1977 例一条都照不到注册路径**（都直接构造 `VectorQaHttpRequest`）⇒ 新写 `VectorQaControllerMappingTest` **6 例 / 341 行**（真起 `RequestMappingHandlerMapping`、19 条逐个 `getHandler`）+ **4 处**反向变异；顺带实测出跨域真预检的**已知分歧**（**#277** / §12 **R10**） |
| **V8d** Servlet 派发面（`OPTIONS` 由谁在哪一层答）（✅ **已交付**） | **原估 0**（本批不在原计划里）→ **实测 ≈1** | **宿主机复验 V8c 时撞出来的第二条真 bug**：`GET /env` 已 200、`1983 例`全绿，但冒烟第②步 `OPTIONS /tasks` 拿到 **200 + `Allow`** 而不是契约的 **204 + 三条 CORS 头**（带 `Origin` 的真预检是 **403**）。⚠ **定位成本比 V8c 更高**：`getHandler` 返回的**也是** `HandlerMethod`（bean 换成 Spring 内部的 `HttpOptionsHandler`）⇒ V8c 那条断言是**假保险**、绿了三轮；要靠 `javap` 反编译 spring-webmvc **6.1.14** 的 `RequestMethodsRequestCondition` 与 `FrameworkServlet.doOptions` 才判清「**两条只改注解的路都不通**」（不写 method 列表 ⇒ 被 `HttpOptionsHandler` 截胡；写全 ⇒ `doOptions` 补一条 `Allow`），还要**真起一个 `DispatcherServlet`** 才能复现线上那一发的逐字节形状。⚠ 代码量与 V8b 同档：主代码 **+136**（新类 `VectorQaOptionsFilter` **108** + `VectorQaController` **+5** + 装配 **+23**）、测试 **+342 / +1 类 / +9 例**（`VectorQaOptionsFilterTest` **310 行**，其中两例要真起 `DispatcherServlet`）、反向验证 **8 处全 RED**（两轮）；⇒ **顺带关闭 #277 / R10**（跨域真预检也是 204 + 三条头；用户已拍板同源部署 ⇒ 不配 allowed origins），并**修掉 V8c 那条假保险** |
| **V9**（本表原写作 V10）文档同步（7 份）+ nginx/灰度 + 前端联调 | ~~3~~ → **文档同步 ≈1 已交付；nginx/灰度 + 前端真机联调仍是遗留** | ⚠ `verify-goldens.sh` **不需要加条目**：它的命令清单**直接从 README 的 bash 块里抽**，V7 只往那个块里补了 `--routes-out=` 一行 ⇒ 第三份 golden 自动进了漂移门禁（脚本本身一行没改）。⚠ nginx 分组表已更新（`04-integration-guide.md` §5.3），但**真机灰度切换与前端联调都需要宿主机**，沙箱里做不了 |
| **合计** | **≈ 41.5 人日**（区间 38–52；V2a +1、V2b −0.5、**V3a −1**（原估 3 → 实测 2）、**V3b 拆成五批后再省 1**（原估 6 → V3b-1 实测 1.5 + V3b-2 实测 1 + V3b-3 实测 1.5 + **V3b-4 实测 1.5** + **V3b-5 实测 0.5**）、**V4 −1**（原估 2 → 实测 1）、**V5 −1**（原估 2.5 → 实测 1.5）、**V6 −2**（原估 4 → 实测 2）、**V7 −3**（原估 6 → 实测 ≈3）、**「V8 golden 设施」−5**（原估 5 → **0**，整行被各批吸收）、**V8 反向验证 −2.5**（原估 4 → 实测 ≈1.5）、**V9 文档 −2**（原估 3 → 实测 ≈1）⇒ 累计净省 **≈18**） | 单人 8–10 周；两人并行约 5 周（V3 与 V7 可拆给两人，V8/V9 依赖前置）。⚠ **本轮据实修正**：上一轮那句「合计随 V6 从 **≈41.5** 降到 **≈39.5**」的算术**本身不自洽**（表里列的净省是 5.5 ⇒ 41.5 − 5.5 = **36**，不是 39.5），而那个「41.5」也是**逐轮加减推算出来的基数**、无从复核 ⇒ 本轮**不再修补推算基数**，改以**逐批实测相加**为准：V1 **4** + V2a **3** + V2b **2.5** + V3a **2** + V3b **6**（1.5+1+1.5+1.5+0.5） + V4 **1** + V5 **1.5** + V6 **2** + V7 **3** + V8 golden **0** + V8 反向验证 **1.5** + **V8b 关停面 1** + **V8c 注册路径面 0.5** + **V8d 派发面 1** + **V8e wire 面 + 关停日志面 1** + **V8f 关停双路径的并发面 0.5** + **V8g 取消对 `pumpRuns()` 的原子性 0.5** + **V8h 关停日志的发生顺序 0.5** + V9 文档 **1** = **≈32.5 人日**（⚠ V9 剩下的 nginx 灰度与前端真机联调**未计入**，它们要宿主机、属遗留；⚠ **V8b / V8c / V8d / V8e / V8f / V8g / V8h 七批都不在原估的 41.5 里**——V8b 是从遗留清单里捞出来的、V8c / V8d / V8e / V8f 都是宿主机真机冒烟撞出来的、**V8g 是跑 V8f 收尾门禁时撞出来的一次间歇性失败**、**V8h 是宿主机复验 V8f/V8g 时撞出来的第六条真机偏差**，所以「净省 ≈18」那个口径**七批都不含**；⚠ **V8e 记 1 人日**：代码只有 194 行，但**两条根因都要探针**——Tomcat 那面写了三个探针类跑遍四条标准 API 与十来个输入变体、还 `javap` 了 `Http11Processor.prepareResponse` 的字节码；日志那面写了第五个探针**真起真退一个 JVM** 五次，才把「JUL 桥在关停时刻被 `LogManager$Cleaner` 拆掉」从「疑似 logback 没 flush」里区分出来；⚠ **V8f 记 0.5 人日**：主代码只有 **+73 行**、测试 **+98 行 / +2 例**，但要把「两行日志」归因到「两条关停路径同一毫秒并发 + `cancelTaskWork` 不清 `runActive`」，得先推翻 **V8b 自己写进 javadoc 的那条「天然幂等」不变式**，再写一颗**确定性**复现并发交错的钉子（`CyclicBarrier` 同毫秒放闸 + `ignoreSigterm=true` 让 `runActive` 挂住），最后 6 处变异里还要判清 2 条 GREEN（`M01` 第一版是**测试面选窄**、`M04` 是**真无观测点**）；⚠ **V8g 记 0.5 人日**：主代码只有 **+15 行**、测试 **+39 行 / +1 例**，但难点全在**定性**上——那 1 例失败是**间歇**的（≈1/11）、单跑绿、整类连跑 10 次全绿、源码与上一批收尾**逐字节相同**，得先排除「是我改坏了」再排除「复跑就绿」，然后从三支结局（waiter 抢先清活跃位 / `child == null` 的赋值窗口 / `launch` 返回之后）里认出**中间那一支**，最后还要给假协作者加**延时旋钮**（`signalDelayMillis` = 400 ms）把微秒级窗口放大成**必然命中**才钉得住；4 处变异里 `G03` 刻意重跑 V8f 的 `M01b` 以证明**重构没弄松上一批的钉**；⚠ **V8h 记 0.5 人日**：代码只有三个方法 + 两个字段 + 一个常量（主代码 **+123 行**里大半是契约注释）、测试 **+62 行 / +1 例**，但难点全在**定位**上——用户的两条猜测（「日志路径没走到」/「logback 没 flush」）**都是错的**，得先写一支**真 JVM + 真 `SIGTERM`** 的探针（旁路 trace + 无视 SIGTERM 的假子进程 + 与生产逐字同形的 `@Bean(initMethod, destroyMethod)`）才能证明「`logSink.info` **确实被调用了**、只是写进了死 appender」，再用 `javap -p -c` 把 Spring 那个三步顺序的 shutdown hook 逐条拆出来；⚠ 本轮另**重跑前批 7 处**，其中 **2 处由 RED 转 GREEN** ⇒ 按纪律查到底并登记「变异面已消除」（**5 → 7**）） |

按本工程的 agent 节奏：**8–10 个批次**（V1–V10 各一批；⚠ **V3 实际已拆成六批**：
V3a + V3b-1…V3b-5，V7 也会拆成 V7a / V7b ⇒ 真实批次数约 **14–16**），
每批一次 `mvn -B test` 全量 + 反向验证 + 文档同步（**7 份**）+ 交付汇报。

---

## 9. 任务计划

| 批次 | 交付物 | 端点 | 依赖 | 验收 |
| --- | --- | --- | --- | --- |
| **V0** ✅**已交付** | 本文评审通过；`02-api-contract.md` 增 §7「vector-qa（19 端点）」；`01-module-mapping.md` 把 **2 行 ➖ 翻成 ⬜**（已决定移植、尚未开工，⬜ 比 🟡 诚实） | 0 | — | ✅ 契约清单与 `vectorQa.ts` **39 个** interface 逐条对上（V0 核对时把初稿的 34 修正为 39，另核出 **10 条键存在性/形状规则**，见 §3.4）；`tblcheck` 7/7 |
| **V1a** ✅**已交付** | `core/vectorqa/` 的**存储层 4 个类**：`VectorQaIds`（115 行）/ `VectorQaStore`（555 行）/ `VectorQaVectors`（116 行）/ `VectorQaJsonl`（58 行），另补 Node 侧的 `writeVectors` / `readVectors` 文件层包装 | 0 | V0 | ✅ golden **A 段 89 例 0 diff**（`parity/dump-vectorqa.js` 718 行 → `vectorqa-golden.json` 21202 字节，md5 `d4ac4377…`，#223 订正）；Java 侧夹具 `VectorQaGolden`（459 行）+ 6 个对拍类 / 43 个方法；f32 往返**整份 sha256 + 前 24 字节 hex + 逐分量**相同；TTL/克隆/列表排序对拍；**反向验证 14/14 真 RED**；`verify-goldens.sh` **23/23**；`mvn -B test` **1483 例全绿**（155 类） |
| **V1b** ✅**已交付** | `core/vectorqa/` 的**文本抽取层 3 个类**：`VectorQaSheet`（114 行，工作表只读视图，`rows()` 可为 null）/ `VectorQaConfig`（610 行）/ `VectorQaTexts`（440 行），对应 `texts.js` 315 行的 **12 个导出** + 2 个私有函数（`DEFAULT_CONFIG`、`suggestConfig`、`suggestIntent`✳、`normalizeConfig`、`cellText`✳、两套 validate、`intentSummary`、`withoutIds`、`splitCell`、`extractTexts`、`buildPreview`、`uniqueTexts`、`queryWarnings`；✳ = Node 侧**未导出**） | 0 | V1a | ✅ golden **D 段 113 例 0 diff**（生成器 718→**1210** 行，`vectorqa-golden.json` **202 例 / 125365 字节**，md5 `3cd6046b…`，**A 段 89 例逐字未变**已用子对象比对实证）；Java 侧夹具 `VectorQaGolden` 459→**587** 行（11 条机械抽取串 + 7 个新入参还原接缝）+ 2 个对拍类 / **21** 个方法；`suggestConfig` 的列名嗅探、`extractTexts` 的去重序、两套 validate 的错误串与 `preview.intent` 挂载位全部逐字相同；**反向验证 24/24 真 RED**（4 处第一轮 GREEN 全是语料盲区，补 4 例 + 改 1 例后转红，判据见 #224）；顺手接上 V1a 只定义未调用的 `assertTotal()` 守卫；`verify-goldens.sh` **23/23**；`mvn -B test` **1504 例全绿**（157 类）；新登记 **#222 / #223 / #224** |
| **V2a** ✅**已交付** | `workbook.js` 的 **CSV 通道** + 两个纯函数：`core/vectorqa/VectorQaWorkbook`（138 行，`{sheets}` 壳 + `summarizeSheets` / `getSheet`）/ `VectorQaCsv`（**577 行**，`readCsv` 的 Buffer 与字符串两条通道，逐层复刻 SheetJS 的 `readSync` 首字节分发 → `read_plaintext` → `parse_xlml` opening 嗅探 → `PRN.dsv_to_sheet_str`）/ `VectorQaTextFormatException`（43 行，带 `branch()`）/ `core/text/JsUtf8`（123 行，WHATWG UTF-8 解码）；`VectorQaSheet` 114 → **162 行**（加 `of()` 工厂与 `toJson()`） | 0 | V1b | ✅ golden **C 段 109 例 0 diff**（`csv` 87 / `workbook` 22；生成器 1210 → **1485** 行，`vectorqa-golden.json` **311 例 / 154972 字节**，md5 `4e2208fd…`，**A 段 89 + D 段 113 例逐字未变**已用子对象比对实证）；Java 侧夹具 `VectorQaGolden` 587 → **740** 行（**19** 条机械抽取串，其中 **6 条抠自 `node_modules/xlsx/xlsx.js`**；+5 个入参还原接缝；`CASE_COUNTS` 从 `Map.of` 换 `Map.ofEntries`）+ 2 个对拍类 / **30** 个方法（另含 **12 个 Java-only 断言**）；**反向验证 46/46 真 RED**（5 处第一轮 GREEN 全是语料盲区，补 4 例 golden + 1 个 Java-only 测试后转红，见 #228）；`verify-goldens.sh` **23/23**（V2a 不新增生成器）；`mvn -B test` **1534 例全绿**（159 类）；新登记 **#225 / #226 / #227 / #228**；⚠ **零新增依赖**（纯 core，宿主无需注册 SPI） |
| **V2b** ✅**已交付** | `workbook.js` 的 **xlsx 通道**（`readWorkbook`）：`server/spi/WorkbookReader`（42 行，AOA 读取接口）/ `server/adapter/PoiWorkbookReader`（92 行，默认实现，入口先过 `isPoiReadable` 守卫）/ `server/config/WorkbookReaderConfiguration`（41 行，`@ConditionalOnClass(XSSFWorkbook.class)`，**独立于** 2D-2 的 `PoiDocumentExtractorConfiguration`）/ `core/vectorqa/VectorQaBinaryFormats`（200 行，`firstbyte` 的 **buffer 支** + `readSync` 分发 `switch` + `isPoiReadable`）/ `core/json/JsNumberNode`（142 行，JS 数字字面量）+ `Json.jsNumber(double)` 工厂；另把 `PoiXlsxTextExtractor.Grid`（原 `:399` 的私有内部类）**提出成三个包级类** `SheetJsCell`(219) / `SheetJsRange`(150) / `SheetJsGrid`(172)，`PoiXlsxTextExtractor` 499 → **116 行**。⚠ 原计划的「把 `readCsv` 的 `zip` / `cfb` 两支改成转交 POI」**已证伪、未做**（台账 **#231**） | 0 | V2a | ✅ golden **B 段 40 例 0 diff**（B1 8 / B2 18 / B3 10 / B4 4；生成器 1485 → **1730** 行、加 `--server-out`，**新文件** `graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json` **28940 字节**，md5 `ae45e633a364d398a2b2147e53cbb594`，**16** 条机械抽取串；**core 那份 311 例逐字节未变**已用 `cmp` 实证）；✅ **2D-2 的 docparse golden md5 一字不动**（`SheetJsGrid` 提取后 `verify-goldens.sh` 实跑逐字节相同）；Java 侧新增夹具 `VectorQaWorkbookGolden`（381 行，含 `compact(key)` 与 16 条 `*Source` 常量）+ **3 个测试类 / 27 个方法**（`PoiWorkbookReaderTest` 424 行 / 18 例、`WorkbookReaderConfigurationTest` 72 行 / 3 例、`VectorQaBinaryFormatsTest` 233 行 / 6 例）；**反向验证 26 处 → 25 RED + 1 条可证明等价（ⓒ）**（4 处第一轮 GREEN：3 处 ⓐ 已补测转红、1 处 ⓒ，见 #233）；`verify-goldens.sh` **23/23**（不新增生成器，但 `vectorqa` 那条现在写两份输出）；`mvn -B test` **1561 例全绿**（**162 类**：core 120/1197 + server 42/364）；新登记 **#229 / #230 / #231 / #232 / #233**；⚠ **零新增依赖**（POI 是 2D-2 已有的 `<optional>`），但**宿主排除 POI 时这条通道条件性 501**，且 `workbookReader` 与 `xlsxTextExtractor` 是两个**不可互换**的覆盖点（`04-integration-guide.md` §4）；⚠ 与 `readCsv` 的关键差别是**两个调用都不传 `raw`** ⇒ `make_json_row` 的 `raw` 求值为 true ⇒ 数字/布尔**保留原类型**、日期是序列号、**SSF 整段不参与**（`core/text/SheetJsFormat` 一处都不用，#229） |
| **V3a** ✅**已交付** | `checks.js` 的**数值核**：`core/vectorqa/VectorQaMaths`（**384 行**，`cosineToRows` / `cosineOfRows` / `normalizeVector` / `quantile` / `describeSorted` / `describeValues` / `makeFineHistogram` / `histogramIndex` / `round4` 九个纯函数 + `EXACT_PAIR_LIMIT` / `HIST_BIN` / `HIST_BINS` / `FINE_BINS` / `FINE_SCALE` 五个常量 + `Stats` / `FineHistogram` 两个值类型）/ `core/vectorqa/VectorQaDataset`（**188 行**，`buildDataset`：float32 读入 → float64 归一化 → `items` / `records` / `names`，三条报错文案逐字照抄）。合计 **572 行新写主代码**，对应 ≈110 行 Node | 0 | V1b | ✅ golden **F 段 55 例 0 diff**（F1 13 / F2 8 / F3 5 / F4 7 / F5 9 / F6 8 / F7 1 / F8 2 / F9 2；生成器 1730 → **2183** 行，`vectorqa-golden.json` **366 例 / 186004 字节**，md5 `b7c384daf74fcb0955aa2c55e781773d`，**A/C/D 三段 311 例逐字未变**已用子对象比对实证、**server 那份 40 例 `cmp` 逐字节相同**（md5 仍是 `ae45e633…`）；同一份语料换 `--work-dir` 重跑两次 md5 相同 ⇒ **确定性已证**）；Java 侧夹具 `VectorQaGolden` 740 → **1147** 行（机械抽取串 **19 → 32** 条，新增 `checksExportsSource` / `exactPairLimitSource` / `histBinSource` / `buildDatasetSource` / `cosineToRowsSource` / `cosineOfRowsSource` / `normalizeVectorSource` / `quantileSource` / `describeSortedSource` / `describeValuesSource` / `fineHistogramSource` / `histogramIndexSource` / `round4Source`；新增 `assertPrefixCovered` 守卫，因为 `maths` 段被两个类共享）+ **2 个对拍类 / 45 个方法**（`VectorQaDatasetTest` 19 + `VectorQaMathsTest` 26，其中 **14 个 Java-only 断言**）；**反向验证 46 处 → 45 RED + 1 条可证明等价（ⓒ）**（2 处第一轮 GREEN：#234 补一行 `round4` 语料转红、#235 是等价变异）；`verify-goldens.sh` **23/23**（不新增生成器）；`mvn -B test` **1606 例全绿**（**164 类**：core **122**/**1242** + server 42/364）；新登记 **#234 / #235 / #236**（含新立**生成器纪律 12**：结果表一律用数组）；⚠ **零新增依赖 · 纯 core · 宿主无需注册任何 SPI/Bean**；⚠ `EXACT_PAIR_LIMIT` 的**近似分支仍未真跑**（阈值已机械抽取 + 变异体钉住，留 V3b，见 §12 R3） |
| **V3b-1** ✅**已交付** | `checks.js` 的**前置纯函数**（「不碰数据集」的那一层）：`core/vectorqa/VectorQaEquivalence`（**370 行**：`equivalenceIndex` / `groupOf` / `parseEquivalenceText` + `Parsed` / `suggestEquivalenceByName`（**两个重载**）+ `Group` / `Suggestion` + `UNKNOWN_IDS_SHOWN=20` / `UNKNOWN_IDS_MORE` / `WARNING_SINGLE_ID` 三条文案）/ `VectorQaRunParams`（**327 行**：`normalizeRunParams` + `RunParams`（**15 字段按 Node 字面量序**）/ `Result` + `splittableColumns` + `PARAM_KEYS` + 五条 `ERROR_*` 文案 + 私有的 `intIn` / `numIn` / `pick`）/ `VectorQaChecks`（**363 行**，⚠ **只落地排序判定那半边**：`AGGREGATES` / `STATUS_LABELS` + 四个 `STATUS_*` / `nearestCombos` + `Combo` / `rankIds` + `Scored` + `Ranked` / `compareFor`（Node 侧**模块私有**）/ `judge` + `Verdict` / `topList` + `TopEntry`）。⚠ 前两个类是**原计划里没有的**（原计划全塞进 `VectorQaChecks`）；唯一的跨面改动是 `JsonValues.isJsWhitespace` 改 `public` | 0 | V3a | ✅ golden **G0 段 159 例 0 diff**（`equivalence` 55 / `runparams` 56 / `ranking` 48；core golden **525 例 / 322168 字节**，md5 `14dda6ef7c686920f232a1fe731225bc`，**既有 523 例逐字未变**已用子对象比对实证、**server 那份 40 例 `cmp` 逐字节相同**）；生成器 2183 → **2766** 行、机械抽取串 **32 → 45** 条（全工程 **61**）；夹具 `VectorQaGolden` 1147 → **1644** 行；3 个测试类 **32** 个方法（含 **17 个 Java-only 断言**）；**反向验证 93 处 → 90 RED + 3 条可证明等价（ⓒ）**；`mvn -B test` **167 类 / 1638 例全绿**；门禁 **23/23**；新登记 **#237–#244**、新立**反向验证纪律 3**；⚠ **零新增依赖 · 纯 core · 宿主无需注册任何 SPI/Bean**（见 `03-parity-testing.md` §3.31） |
| **V3b-2** ✅**已交付** | `checks.js` 的**文本体检**（只有 **≈78 行 Node**：`textChecks`（`:900–:976`）+ `PLACEHOLDER_RE`（`:27`））：`core/vectorqa/VectorQaTextChecks`（**420 行**：八个 record `Result` / `Summary` / `MissingRow` / `MissingCount` / `ThinRow` / `ThinSummary` / `PlaceholderRow` / `PlaceholderSummary` + `shortLabel` + 七个 `REASON_*` / `LABEL_*` 文案常量；⚠ `short` 是 Java 保留字 ⇒ 组件名 `shortRows`、JSON 键仍写 `short`）+ **共享工具类** `core/json/JsObjectKeys`（**118 行**，JS 的 `OrdinaryOwnPropertyKeys`：整数样键提前 + 数值升序 + 去重，`MAX_ARRAY_INDEX = 2^32-2`。⚠ **原计划里没有**、且**不属于 vector-qa** ⇒ 落在 `core/json/`，第一个非 vector-qa 的调用方应当直接复用） | 0 | V3b-1 | ✅ golden **I 段 57 例 0 diff**（fieldMissing 12 / thin 23 / placeholder 11 / histogram 8 / shape 3；core golden **582 例 / 468743 字节**，md5 `6580f4fba0b1d5ea3e1fc21411671cb8`，**既有 525 例逐字未变**已用子对象比对实证、**server 那份 40 例 `cmp` 逐字节相同**）；生成器 2766 → **3342** 行、机械抽取串 **45 → 47** 条（全工程 **63**）；夹具 `VectorQaGolden` 1644 → **1769** 行；1 个测试类 **13** 个方法（含 **8 个 Java-only 断言**）；**反向验证 57 处 → 56 RED + 1 条可证明等价（ⓒ）**；`mvn -B test` **168 类 / 1651 例全绿**；门禁 **23/23**；新登记 **#245–#248**、新立**生成器纪律 13**（编码后的产物必须递归断言「没有 `undefined`」）；⚠ **零新增依赖 · 纯 core · 宿主无需注册任何 SPI/Bean**（见 `03-parity-testing.md` §3.32） |
| **V3b-3** ✅**已交付** | `checks.js` 的**易混淆 ID 对与判定汇总**（**≈237 行 Node**：`buildPairs`（`:669–:806`，138 行）+ `summarizeJudged`（`:809`）/ `byIdAccuracy`（`:831`）/ `idTierOf`（`:853`）/ `idTierLabel`（`:860`）/ `idHealth`（`:868`）/ `wrongByRank`（`:890`）六个汇总函数 + `TIERS` / `TIER_LABELS` / `DIAGNOSES` / `EVIDENCE_TYPES` / `EVIDENCE_LABELS` / `MAX_EVIDENCE=10` / `SHARED_TEXT_MIN_IDS=3` / `ID_TIERS` / `MAX_CONFUSED_WITH=3` 九组常量）：`core/vectorqa/VectorQaPairs`（**1399 行**，十四个 record + `Judged` / `Identified` 两个鸭子类型接口 + 四个比较器 + 三处 JS 语义缝）；⚠ 顺带把 `VectorQaMaths.describeValues` 里那句排序提成**公共 API** `VectorQaMaths.sortValues`（`buildPairs` 的 `correctMargins` 与 V3b-4 的 `interVals` 共用一处实现） | 0 | V3b-2 | ✅ golden **H 段 95 例 0 diff**（constants 4 / `summarizeJudged` 8 / `wrongByRank` 4 / `byIdAccuracy` 11 / `idTierOf` 3 / `idTierLabel` 3 / `idHealth` 13 / `buildPairs` 49，含 **2 条 throws**；core golden **677 例 / 654185 字节**，md5 `dbc81c54d620ea9c70ea0a9d5e3b4379`，**既有 582 例逐字未变**已用子对象比对实证、**server 那份 40 例 `cmp` 逐字节相同**、确定性**三跑**实证）；生成器 3342 → **4272** 行、机械抽取串 **47 → 63** 条（全工程 **79**）；夹具 `VectorQaGolden` 1769 → **2137** 行；1 个测试类 **19** 个方法（含 **11 个 Java-only 断言**）；**反向验证 96 处 → 92 RED + 4 条可证明等价（ⓒ）**（第一轮 83 RED + 13 GREEN ⇒ **补 9 例语料**后 9 条转红、4 条给出按产物证明的等价判据，见 **#251**）；`mvn -B test` **169 类 / 1670 例全绿**；门禁 **23/23**；新登记 **#249–#251**；⚠ 顺手修掉一处**真实移植缺陷**（`ConflictTally.count` 初值 1 + 无条件自增 ⇒ 每种冲突组合整体多 1，见 **#250**）；⚠ **零新增依赖 · 纯 core · 宿主无需注册任何 SPI/Bean**（见 `03-parity-testing.md` §3.33） |
| **V3b-4** ✅**已交付** | `checks.js` 的**库内质检主体**（**≈300 行 Node**：`runChecks`（`:371–:668`，**288 行全函数体**）+ `openMatrixWriter`（`:347–:361`）+ `csvCell` + `SEVERITIES` / `SEVERITY_LABELS` 两组分级常量）：`core/vectorqa/VectorQaChecks` 363 → **1390 行**（十项明细 + `summary` 八键 + `details` 十一张表 + **21 个 record** + `OutlierDraft` 中间态 + 承接降阈值副本的**五参重载**）、**新建** `VectorQaMatrixWriter`（**157 行**：BOM 只一次 / 行尾恒 CRLF / 前两行表头各**两个**前导逗号 / `toFixed(6)` / `.tmp`→改名原子落盘 / `abort` 删 tmp）、**新建** `VectorQaCsvExport`（**45 行**，本批只装 `csvCell`） | 0 | V3b-3 | ✅ golden **G 段 32 例 0 diff**（常量面 **1** / `openMatrixWriter` **6** / 全量产物 **5** / `pick` 投影 **17** / `keys` 投影 **1** / 自定义投影 **2**；core golden **709 例 / 855123 字节**，md5 `029ce51d5ede617a50ed8a6904065a14`，**既有 677 例逐字未变**已用子对象比对实证（`changed 0 / added 5`）、**server 那份 40 例 `cmp` 逐字节相同**）；生成器 4272 → **4719** 行、机械抽取串 **63 → 67** 条（全工程 **83**）；夹具 `VectorQaGolden` 2137 → **2469** 行；1 个测试类 **20** 个方法（含 **13 个 Java-only 断言**）+ 新增 `JsonPaths`（**72 行**）；**反向验证 74 处 → 70 RED + 4 条可证明等价（ⓒ）**（第一轮 61 RED + 13 GREEN ⇒ **补 5 例语料 C2–C5** 后 9 条转红、4 条给出按产物证明的等价判据、1 条（`rate` 的零除保护）因 `JSON.stringify(NaN)` 与 `Json.jsNumber(NaN)` **都折成 `null`** 而 golden 抓不住 ⇒ 改由 Java-only 钉对象层，见 **#253**）；`mvn -B test` **170 类 / 1690 例全绿**；门禁 **23/23**；新登记 **#252–#253**；⚠ **关闭红线第 8 条**（`EXACT_PAIR_LIMIT` 近似分支本体真跑过）⇒ §12 的 **R3 翻 ✅**；⚠ **零新增依赖 · 第五次连续纯 core · 宿主无需注册任何 SPI/Bean**（见 `03-parity-testing.md` §3.34） |
| **V3b-5** ✅**已交付** | ~~`VectorQaCsv`~~ **`VectorQaCsvExport`** **补齐**（⚠ **改名**——`VectorQaCsv` 这个名字 **V2a 已用于 `readCsv`**，而 `checks.js` 那一面是**导出** CSV 的**十一张**列表 + BOM/CRLF + getter 拼接，两者方向相反、绝不能混；V3b-4 已先把 `csvCell` 装进去）：`checks.js:975–:1026` 的 **52 行 Node**（`pct` / `directionText` / `conflictText` / `evidenceText` / `BY_ID_COLUMNS` / `DETAIL_COLUMNS` / `toCsv`）⇒ `VectorQaCsvExport` 45 → **668 行**（**新写 623**，**≈12.0×**）：`Column` record（`get` / `plain` **恰有一个非空** = Node 的 `c.length > 2`）+ `BY_ID_COLUMNS` **10 列** + 11 个具名列常量 + `DETAIL_COLUMNS`（`LinkedHashMap` 保键序，**11 张表 / 101 列**）+ `detailColumns` / `detailCsv` / `toCsv` + 私有 `lift`（承接 `looById` 的 `...BY_ID_COLUMNS` **展开**）+ `joinTopk` / `joinConfused` / `joinEvidence` / `jsString` / `csvCell(Object)` | 0 | V3b-4 | ✅ golden **K 段 30 例 0 diff**（列定义面 **5** / `pct` **1** / `directionText` **2** / `conflictText` **2** / `evidenceText` **2** / `toCsv` **3** / **十一张明细表 15**；core golden **709 → 739 例 / 950116 字节**，md5 `41c71c3d0793e9a458e24a5b4c9fac50`，**既有 709 例逐字未变**已用子对象比对实证（既有顶层键里**只有 `caseCounts` 变了**、新增顶层键 = **7 个 `*Source`** + `csvexport`），**server 那份 40 例 `cmp` 逐字节相同**）；生成器 4719 → **5118** 行、机械抽取串 **67 → 74** 条（全工程 **83 → 90**）；夹具 `VectorQaGolden` 2469 → **2566** 行；**新建** `VectorQaCsvExportTest` **746 行 / 21 方法**（13 个分组 + **8 个 Java-only**）；**反向验证 89 处 → 86 RED + 3 条可证明等价（ⓒ）**（见 §7.2 与台账 **#256**）；`mvn -B test` **171 类 / 1711 例全绿**；门禁 **23/23**；⚠ `BY_ID_COLUMNS` / `DETAIL_COLUMNS` 的键集来自**常量表** ⇒ `JsObjectKeys` 实测**不需要**（`LinkedHashMap` 保键序就够）；⚠ **红线第 10 / 11 条双双翻 ✅**，**第 12 条**剩下的**生成条件三值逻辑**（`existsSync(matrix) \|\| excluded.size ? null : matrix`）仍属 **V7**；⚠ **零新增依赖 · 零新类 · 第六次连续纯 core · 宿主无需注册任何 SPI/Bean**；⚠ **`checks.js` 到此整文件清零**（§8.1 已据实修正账面余额） |
| **V4** ✅**已交付** | **`VectorQaEvaluate`（1013 行，新增 1 个主类）**：`evaluate.js` 的 **161 行代码**（整文件 172 行）**整文件清零**——`parseTestset` / `runEvaluate` / `rejectionSweep` 三个函数 + evaluate 自己那份 `DETAIL_COLUMNS`（**3 张表 / 35 列**）+ 十个 record + `Rejectable` 一个接口 | **实测 ≈1**（原估 2） | V3b-4、V3b-5 | golden **J 段 44 → 53 例**（原估 ≈30：表面与常量 5 / `parseTestset` **18** / `runEvaluate` **17** / `rejectionSweep` **9** / CSV 导出与列定义 4，含 2 条 throws；⚠ **交付时 44**，反向验证补 **9 例**）+ **7 条**机械抽取串 ⇒ core **81** 条 / 全工程 **97** 条；夹具 `VectorQaGolden` 2566 → **2757** 行；测试类 `VectorQaEvaluateTest`（**1201 行 / 27 个方法** = 15 分组 + **12 个 Java-only**，Java-only 累计 **94 → 106**）；core golden **739 → 792 例 / 1217853 字节**、md5 `ec05d1daf841560548a3f14ce78b83ad`，**server 那份 40 例 `cmp` 逐字节相同**；反向验证 **115 处 → 109 RED + 6 条可证明等价（ⓒ）**（第一轮 99 RED + 16 GREEN；16 条里 **10 条是语料缺口** ⇒ 补 **9 例** golden 后全部转红，**6 条给出等价证明**；累计 **565 → 680 处** = **657 RED + 23 ⓒ**，「跑绿先怀疑夹具」累计 **103 → 119**）；⚠ **红线不新增也不关闭**、⚠ **`joinTopk` 由 private 放宽成包内可见**（`detailCsv` 委托 `toCsv`）、⚠ 台账 **#256** 的预言兑现（**N01 由 ⓒ 转 RED**） |
| **V5** ✅**已交付** | **`VectorQaEmbed`（517 行）+ 三个原计划里没有的类**：`VectorQaException`（**135 行**，`embed.js` 的 `class VectorQaError extends Error` ⇒ 五个 `code` + `statusCode` + `jsString()`）/ `VectorQaEmbeddingPort`（**62 行**，对 `EmbeddingService` 的**三方法**只读接口）/ `VectorQaEmbeddingAdapter`（**52 行**，默认实现）：`embed.js` 的 **103 行代码**（整文件 134 行）**整文件清零**——`embedAll` / `embedQueries` / `segmentHash` / `segFile` / `EMBED_SEGMENT_SIZE=100` | **实测 ≈1.5**（原估 2.5） | V1 | ✅ golden **E 段 73 → 79 例**（原估 ≈30：E0 导出面与常量 **5** / E2 `embedAll` 正常路径 **8** / E3 断点续跑 **18** / E4 错误与取消 **17** / E5 缓存一致性抽检 **14** / E6 `embedQueries` **17**；⚠ **交付时 73**，反向验证补 **6 例**）+ **28 条**机械抽取串 ⇒ core **109** 条 / 全工程 **125** 条；夹具 `VectorQaGolden` 2757 → **2938** 行；测试类 `VectorQaEmbedTest`（**926 行 / 6 个 `@Test` + 1 个 `@AfterAll` 覆盖守卫** = 6 分组 + **2 条 Java-only**，Java-only 累计 **106 → 108**）；core golden **792 → 871 例 / 1426195 字节**、md5 `3c4afdadaf853f9e38829234affd3d38`，**server 那份 40 例 `cmp` 逐字节相同**、**双跑 `cmp` 逐字节相同**；反向验证 **118 处 → 106 RED + 6 ⓒ + 3 ⓓ + 3「变异面已消除」**（第一轮 114 处 97 RED + 17 GREEN；17 条里 **6 条是语料缺口** ⇒ 补 **6 例** golden 后全部转红、**6 条给出等价证明**、**3 条是不可达的防御分支**、**3 处变异面在扫描前就已被改掉**；累计 **680 → 798 处** = **763 RED + 29 ⓒ + 3 ⓓ + 3 消除**，「跑绿先怀疑夹具」累计 **119 → 125**）；`mvn -B -o test` **173 类 / 1738 例全绿**（⚠ 与 V4 **同数不同构**：core 1374→**1380**、server 364→**358**，后者是 `NodeParityTest` 的 6 例因工作区外 `data/` 目录消失而**整类自跳过**，见 §7.3）；门禁 **23/23**；⚠ **红线不新增也不关闭**（§6 那 20 条里没有一条讲 `embed.js`）、⚠ **零新增依赖 · 零新 Bean · 零新 SPI 注册**（`VectorQaEmbeddingAdapter` 只是普通类，**尚未装配**，注册成 Bean 是 V7b 的事 ⇒ `docs/04` 的 `@Bean` **19** / Bean 覆盖点 **17** 未变）、⚠ **第七次连续纯 core**；⚠ 反向验证逼出**四处收口**：`jsString()` 的**空 message 不带冒号**（`Error.prototype.toString()` 口径）、**删 `PARTIAL_DIR_NAME` 死常量**、`segmentHash` 的**空值口径改成与 JS 逐字一致**、**删 `numberOf`**（`configuredDim` 缺键给 **NaN** 而不是兜 `0`）；⚠ 新登记 **#260–#262**（**#260** E 段的跨面结论 / **#261** 反向验证的四类处置 / **#262** 孤儿 harness 事故 + `RED` 计数器判据写反） |
| **V6** ✅**已交付** | **`VectorQaWorker`（321 行）+ `VectorQaWorkerMain`（273 行）**（⚠ 原计划只有一个类，实测「业务」与「CLI」必须拆开）+ **`VectorQaWorkerLauncher` SPI（95 行）+ `ForkedJvmVectorQaWorker`（371 行）+ `InProcessVectorQaWorker`（109 行）**：`worker.js` 的 **85 行代码**（整文件 105 行）**整文件清零** ⇒ ⚠ **`tools/vector-qa/` 七个 Node 文件全部移植完毕** | **实测 ≈2**（原估 4） | V3b-4、V4 | golden **M 段 52 例 0 diff**（⚠ **原计划「子进程不进 golden」被推翻了一半**：靠 `Options` 的四个接缝把 `process.pid` / `process.send` / `writeJsonAtomic` / `Date.now()` 钉住 ⇒ 「进程内一次完整运行」可复现）+ **4 个 Java-only 方法**；**真 fork 冒烟四种形态已实测**（fat jar + `PropertiesLauncher` + `env -i` / exploded classes / SIGTERM ⇒ **143** / 父死子亡 ⇒ **2**）；反向验证 **130 处 → 124 RED + 5 条可证明等价/不可达 + 1 条变异体编译不过**；⚠ **关闭红线第 12 条**（20 条全部落地）、**零新增错误码**、**端点数仍 0**、**`@Bean` 19 → 20** |
| **V7a** ✅**已交付**（与 V7b 合并成一轮 **V7**） | `routes/vector-qa.js` 的**只读半**（端点 1/2/4/11/12/13/14/18）+ 路由表 + 响应外壳 + 404/OPTIONS：`server/web/VectorQaRouter`（**393** 行，19 条映射规则 + `matchRoute` + WHATWG 口径的最小 URL 解析 + `removeDotSegments` + `sendJson` / `sendError` / `envelope` + `RAW` 哨兵）/`VectorQaController`（**104** 行，Servlet 皮：`read` / `write` / `dispatch` 三面）/`VectorQaRouteContext`（**87** 行，`parseBody` 的 20MB 上限与严格 JSON）/`VectorQaHttpRequest`(38) / `VectorQaHttpResponse`(88) / `VectorQaQuery`(120) / `server/service/VectorQaRouteException`(89) / `VectorQaLogSink`(60) / `core/vectorqa/VectorQaDetailRows`(169，⚠ V8 抽 seam 后 **177**；14 张明细表的 round-trip)。⚠ **原计划的 `VectorQaBodyLimitFilter` 没做、也不该做**：20MB 上限必须留在 `VectorQaRouteContext.body()` 里，因为 Node 的 `parseBody` 是「**先累积再判长度**」（`bodyOver20MbIs413` 与 `bodyChunksAfterTooLargeAreIgnored` 两例钉的就是这个次序），挪进 Servlet `Filter` 会变成「读之前就拒」⇒ 与 golden 分叉（取舍 ①，见 `03-parity-testing.md` §3.39） | **8** | V1–V6（✅ **全部已交付**） | ✅ golden **L 段 182 例 0 diff**（只读半**实测 93 例**：`route*` **11** / `body*` **5** / `env*` **3** / `tasks*` **14** / `taskDetail*` **13** / `items*` **20** / `export*` **4** / `matrix*` **3** / `suggestEquivalence*` **6** / `internalError*` **2** / `runDetail*` **12**）；响应头逐字节（`application/json;charset=utf-8` **无空格** vs 导出 CSV 的 `text/csv; charset=utf-8` **有空格**）；**端点数 0 → 19**、`@Bean` **20 → 26**、Bean 覆盖点 **18 → 24** |
| **V7b** ✅**已交付**（与 V7a 合并成一轮 **V7**） | `routes/vector-qa.js` 的**写半**（端点 3/5/6/7/8/9/10/15/16/17/19）+ 作业登记处 + 维护定时器：`server/service/VectorQaService`（**1380** 行，19 个端点的业务半）/`VectorQaJobRegistry`（**1135** 行，两条全局串行队列 + 位置号 + 取消 + 删除 + 重启恢复 + `prune`）/`VectorQaMaintenance`（**86** 行，`initMethod="start"` 一次 reconcile+prune、之后每小时一次 prune）；另把 V6 的三个类**扩**了：`VectorQaWorkerLauncher` SPI 95 → **148**（补 `awaitExited` / `exit` / `terminate` / `destroy` / `cancel` 的 `Run` 面）、`ForkedJvmVectorQaWorker` 371 → **416**、`InProcessVectorQaWorker` 109 → **131**（⚠ V8 修 `alive()` 竞态后 **139**）。⚠ **只有一个测试类**（取舍 ②）：`VectorQaRoutesEndpointTest`（95 行）跑 `VectorQaRoutesGolden`（**1745** 行）的 182 例脚本回放——因为 embed 的**队列状态跨例继承**，拆成多个类会互相踩 | **11** | V6 ✅、V7a ✅ | ✅ golden **L 段 182 例 0 diff**（写半**实测 89 例**：`createTask*` **14** / `putConfig*` **11** / `putIntent*` **7** / `startEmbed*` **9** / `cancel*` **6** / `createRun*` **13** / `uploadTestset*` **10** / `evaluate*` **4** / `putEquivalence*` **7** / `cloneTask*` **2** / `deleteTask*` **4** / `maintenance*` **2**；⚠ 93 + 89 = **182**，两半恰好铺满、不重不漏）；状态机全路径（取消 / 删除中 / 重启恢复 / prune）逐例对上；**新文件** `vectorqa-routes-golden.json` **471825 字节** / md5 `b70b488032ccd063d1d799c7241624e6`；✅ core golden **923 例逐字节未变**（md5 仍 `5f80e76f7b56b82921fd5d0ed1edbae2`）、server workbook 那份仍 **40 例** / md5 `ae45e633a364d398a2b2147e53cbb594` |
| **V8** ✅**已交付** | 反向验证 **92 处**（目标 ≥60）+ 夹具补全（V7 已顺带补 3 个测试类：`VectorQaDetailRowsTest` 8 例 / `VectorQaControllerTest` 7 例 / `VectorQaWorkerLauncherTest` 8 → 10 例 / `ServerConfigurationWiringTest` 3 → 5 例）+ **C8 的 54 例对照表**（§7.4） | — | V7b ✅ | ✅ **92 处 → 详见 §7.2 与 `03-parity-testing.md` §3.39**；判定一律解析 `target/surefire-reports/*.xml`（`tests>0` 才算跑到，否则记 `INVALID`；`COMPILATION ERROR` 单列 `COMPILE-RED`），五个测试面分别打：`routes`（`VectorQaRoutesEndpointTest` 186 例）/ `web`（`VectorQaControllerTest`）/ `launcher`（`VectorQaWorkerLauncherTest`）/ `wiring`（`ServerConfigurationWiringTest`）/ `detail`（`VectorQaDetailRowsTest`）；⚠ 本轮**字面量纪律**照 V6 那条执行：Java 独有常量的期望值一律写字面量、不许引被测常量 |
| **V8b** ✅**已交付**（⚠ 原计划里没有这一批，是从 V7/V8 的**遗留清单**里捞出来的） | **父进程关停面**（= §5 D1「父死子亡」双保险里**父进程那一重**）：`VectorQaMaintenance` 装/摘 JVM shutdown hook（86 → **178** 行；`start()` 装 `vector-qa-shutdown`（**显式非守护**）、`stop()` **先取消作业**再关定时器**最后**摘 hook）+ `VectorQaJobRegistry.cancelAllInFlight()`（1135 → **1202** 行；按 `taskId` 逐个**复用** `cancelTaskWork(taskId,false)`，再等 `exited` **闩** `KILL_WAIT_MILLIS`、不退就 `destroy()` 再等一轮 ⇒ 与 `deleteTaskFully` 同一套序列、只是**不删目录**）+ 两处注释同步（`ForkedJvmVectorQaWorker` 416 → **418**、core 的 `VectorQaWorkerMain` **+1**）+ `GraphBuilderServerConfiguration` 的 Bean javadoc **+6** ⇒ 主代码 **+168 行**；新增 `VectorQaMaintenanceTest`（**9 例 / 443 行**，**Java-only**）+ `ServerConfigurationWiringTest` 补 **2 条断言**（`shutdownHook()` 非空 + 线程名字面量）⇒ 测试 **+457 行 / +1 类 / +9 例** | — | V8 ✅ | ✅ **`mvn -B -o test` BUILD SUCCESS：179 类 / 1977 例**（core **133**/**1399** + server **46**/**578**，failures=0 errors=0）；`bash parity/verify-goldens.sh` → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**，三份 golden 的 md5 **逐字未变**（**零语料改动**：关停面 Node 侧没有对位物 ⇒ 不进 golden）；反向验证 **17 处 → 15 RED + 2 处变异面已消除**（累计 **1020 → 1037**，详见 §7.2 与 `03-parity-testing.md` **§3.40**、台账 **#273–#274**）；⚠ **真机 `kill -TERM` / `kill -9` 未验**（沙箱禁绑端口、也不允许真退一个 JVM）⇒ 步骤见 `../V9-host-runbook.md` **§5** 与 `04-integration-guide.md` **§8.3**，**V9 切换前照跑一次** |
| **V8c** ✅**已交付**（⚠ 原计划里没有这一批，是 **V9 宿主机冒烟**第①步撞出来的） | **Spring 注册路径面**：修掉 V7 的**双前缀 bug**（方法级 `@RequestMapping` 写成绝对前缀 ⇒ 与类级**拼接**成 `/api/vector-qa/api/vector-qa/**` ⇒ **19 个端点真机上全部 404**）⇒ 改成相对路径 `{"", "/**"}`，`VectorQaController` **104 → 119** 行；新增 `VectorQaControllerMappingTest`（**6 例 / 341 行**，**Java-only**）钉住注册面 ⇒ 测试 **+341 行 / +1 类 / +6 例** | — | V8b ✅ | ✅ **`mvn -B -o test` BUILD SUCCESS：180 类 / 1983 例**（core **133**/**1399** + server **47**/**584**，failures=0 errors=0）；`bash parity/verify-goldens.sh` → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**，三份 golden 的 md5 **逐字未变**（**零语料改动**：注册路径 Node 侧没有对位物 ⇒ 不进 golden）；反向验证 **4 处 → 4 RED**（累计 **1037 → 1041**，详见 §7.2 与 `03-parity-testing.md` **§3.41**、台账 **#276–#277**）；⚠ **真机复验未做**（沙箱禁绑端口）⇒ 重新 `mvn -B -o -DskipTests package` 出 fat jar，照 `../V9-host-runbook.md` §6 跑第①步（`GET /api/vector-qa/env` 应是 **200**） |
| **V8d** ✅**已交付**（⚠ 原计划里没有这一批，是**宿主机复验 V8c** 时撞出来的） | **Servlet 派发面**：`OPTIONS /api/vector-qa/**` 原先被 Spring 的 `HttpOptionsHandler` 截胡（**200 + `Allow`**，`dispatch` 一次都不跑）、带 `Origin` 的真预检被 CORS 层答 **403** ⇒ 新增 `server/web/VectorQaOptionsFilter`（**108 行**，`extends OncePerRequestFilter`，第 **27** 个 `@Bean @ConditionalOnMissingBean`）在进 `DispatcherServlet` **之前**把这一发交回 router（不抄一份头 / 不读请求体 / 只拦这一条前缀 / router 不管就交回 chain）；`VectorQaController` **119 → 124**（抽出 `urlOf`）；新增 `VectorQaOptionsFilterTest`（**9 例 / 310 行**，**Java-only**，含两例**真起 `DispatcherServlet`**）并**修掉 V8c 那条假保险** ⇒ 测试 **+342 行 / +1 类 / +9 例**；`@Bean` **26 → 27**、Bean 覆盖点 **24 → 25**（vector-qa **7 → 8**）、端点数仍 **19** | — | V8c ✅ | ✅ **`mvn -B -o test` BUILD SUCCESS：181 类 / 1992 例**（core **133**/**1399** + server **48**/**593**，failures=0 errors=0，`01:10`）；`bash parity/verify-goldens.sh` → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**，三份 golden 的 md5 **逐字未变**（**零语料改动**，连续第四个：那三条头 Node 侧有对位物、V7 已移植，V8d 补的「谁在哪一层答」没有对位物 ⇒ 不进 golden）；反向验证 **8 处 → 8 RED**（累计 **1041 → 1049** = **1000 RED** + 35 ⓒ + 8 ⓓ + 5 消除 + 1 无效变异，详见 §7.2 与 `03-parity-testing.md` **§3.42**、台账 **#279**）；✅ **#277 / §12 R10 关闭**；⚠ **真机复验未做**（沙箱禁绑端口）⇒ 重新 `mvn -B -o -DskipTests package` 出 fat jar，照 `../V9-host-runbook.md` §6 跑第②步（`OPTIONS /tasks` 应是 **204 + 三条头**、**无** `Allow` / `Accept-Patch`） |
| **V8e** ✅**已交付**（⚠ 原计划里没有这一批，是**宿主机复验 V8d** 时撞出来的第三、第四条真 bug） | **wire 面 + 关停日志面**：① CSV 下载与相似度矩阵下载的 `Content-Type` 在真机 wire 上是 `text/csv;charset=utf-8`（**分号后少一个空格**），根因是 Tomcat 对这个头有**特例**（先解析成 `contentInfo`、提交时再重新序列化）⇒ 探针实测 `setContentType` / `setHeader` / `addHeader` / 小写 **四条标准 API 全部归一化**、输入侧十来个变体一个都救不回来 ⇒ **纯 Servlet API 表达不出带空格的字面量**；修法是新增 `server/web/ContentTypeWriter`（**155 行**，**全程反射、不 import 任何 `org.apache.catalina.*`**）：标准 `setHeader` → 字面量相同就**短路** → 否则剥 `ServletResponseWrapper` 链 + 反射 `ResponseFacade#response` 拿到 `coyote.getMimeHeaders()`、**先 `setContentType(null)` 清掉两侧 `contentInfo`**（`Http11Processor.prepareResponse` 字节码偏移 **223–243** 会用它**覆盖**头表 ⇒ 这步不能省）再逐字塞回去，反射任一步失败**静默降级**（绝不丢头）；⚠ **顺带修掉同族第三处**：org-graph 的 SSE（`AuditStreamController` **135 → 143**）；⚠ **同族第四处刻意没修**：`GraphBuilderToolsController` 走 `ResponseEntity`，只把它那条**在真机上是假的** javadoc 据实纠正（**+9**，零行为变化）。② §5.1 优雅关停**行为全对**但那行「`[vector-qa] 关停：已取消在跑/排队作业 N 个`」**凭空消失**，根因**不是** logback 没 flush：`VectorQaLogSink.SYSTEM` 走 `System.Logger`，JDK 内建的 `LoggerFinder`（`LoggingProviderImpl$JULWrapper`，`ServiceLoader` 实测为空）把它接到 **JUL**、Boot 再用 `SLF4JBridgeHandler` 接到 logback，而 `java.util.logging.LogManager` **自己**的关停钩子（`LogManager$Cleaner`）会先 `reset()` 掉所有 JUL handler ⇒ **桥被拆**（探针实测运行期 `1[SLF4JBridgeHandler]`、**关停时刻 `0[]`**，3/3 次复现；同时刻直接走 SLF4J 的那条**每次都落盘**）；修法是换成 **SLF4J**、**logger 名字面量不变**（**60 → 84** 行）⇒ 主代码 **+209 行**（vector-qa 计数内 **+194**）；新增 `ContentTypeWriterTest`（**9 例 / 317 行**：真 connector `Response` + `ResponseFacade` **不绑端口**，按 `prepareResponse` 的规则投影出「wire 值」再断言，含**根因对照组**「只用 `setHeader` ⇒ 少空格」与两个真端点的端到端）+ `VectorQaLogSinkTest`（**4 例 / 149 行**：logback `ListAppender` + 把 JUL 根 handler **全摘掉**复现关停时刻）+ `ServerConfigurationWiringTest` 补 **1 条断言**（`logSink()` `isSameAs` `SYSTEM`，例数仍 **8**）⇒ 测试 **+471 行 / +2 类 / +13 例** | — | V8d ✅ | ✅ **`mvn -B -o test` BUILD SUCCESS：183 类 / 2005 例**（core **133**/**1399** + server **50**/**606**，failures=0 errors=0）；`bash parity/verify-goldens.sh` → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**，三份 golden 的 md5 **逐字未变**（**零语料改动**，连续第五个：wire 头的形状与那行日志文案 Node 侧**都有**对位物、早在 golden 里，本批改的是「谁在哪一层把它写出去」）；反向验证 **12 处 → 12 RED**（累计 **1049 → 1061**，详见 §7.2 与 `03-parity-testing.md` **§3.43 / §3.44**、台账 **#281–#283**）；⚠ **真机复验待用户重打包**（沙箱禁绑端口）⇒ 步骤见 `../V9-host-runbook.md` **§6 第 ⑦⑧ 步**（`Content-Type` 分号后**必须有那一个空格**）与 **§5.1**（SIGTERM 后 stdout 要出现那行关停日志） |
| **V8f** ✅**已交付**（⚠ 原计划里没有这一批，是**宿主机复验 V8e** 时撞出来的第五条真 bug） | **关停双路径的并发面**：真机 SIGTERM 时那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」打了**两行**（同一毫秒、线程名分别是 `[tor-qa-shutdown]` 与 `[ionShutdownHook]`），而手册 §5.1 的判据是「**一行**」。根因：`VectorQaMaintenance` 有**两条**关停路径（`start()` 装的 JVM shutdown hook + Spring 的 `@Bean(destroyMethod = "stop")`），真机 SIGTERM 下**同一毫秒并发**；而 `VectorQaJobRegistry.cancelTaskWork(taskId, false)` 对**活跃**运行只置 `cancelled` 标志、**不清** `runActive`（清它是 waiter 线程在子进程退出**之后**的事）⇒ 两路都数到同一个作业、各返回 1、各打一行、各发一发 SIGTERM、各等一轮 5 s ⇒ **关停墙钟可能翻倍**（取消幂等 ⇒ 盘上与子进程**行为无害**）。⚠ **V8b 写进 javadoc 的那条不变式是假的**：「`cancelAllInFlight()` 天然幂等 ⇒ 第二路返回 0、连日志都不打」**只在顺序调用时成立**，而旧测试 `hookAndDestroyPathDoNotCancelTwice` 钉的正是顺序交错 ⇒ `1992 例全绿` 照不到。修法是 `cancelAllInFlight()` 在 `lock` 里**逐 job 认领**（`EmbedJob` / `RunJob` 各加 `volatile boolean shutdownClaimed`）——认领到的才取消 / 才等 `exited` 闩 / 才计数，没认领到的**立刻返回 0**；⚠ **刻意不做**「只取消一次」的一次性闸门（会漏掉两路之间**新排进来**的作业），认领挂在 **job 对象**上 ⇒ 新作业标志天然 `false`、后到那一路照样认领；⚠ 新增 `releaseClaims(...)` **只在半途抛异常时**回滚；⚠ `cancelInFlight()` **仍不走 `synchronized`**（抢 `this` 监视器会让后到那一路阻塞着等前一路 5 s + 5 s ⇒ 墙钟翻倍）；⚠ `cancelTaskWork` **一行未动**（golden 对拍面 `routes/vector-qa.js:552`）⇒ `VectorQaJobRegistry` **1202 → 1265**、`VectorQaMaintenance` **178 → 188**（两处假 javadoc 据实纠正）⇒ 主代码 **+73 行**、**零新类 / 零新 `@Bean` / 零改 `pom.xml`**；`VectorQaMaintenanceTest` **9 → 11 例**（**零新增测试类**）：`hookAndDestroyPathRacingCancelOnlyOnce`（`CyclicBarrier` 同毫秒放闸 + `launcher.ignoreSigterm = true` 让 `runActive` **挂住** ⇒ **确定性**复现真机交错；断 `signals` `containsExactly("SIGTERM","SIGKILL")`、日志 `containsExactly` **一行**、盘上 `cancelled`、活跃位已清）+ `racingPathsClaimAnInFlightEmbeddingJobOnlyOnce`（向量化那一侧的同款 = **第二个观测点**，且不吃那 5 s）⇒ 测试 **+98 行 / +2 例** | — | V8e ✅ | ✅ **`mvn -B -o test` BUILD SUCCESS：183 类 / 2007 例**（core **133**/**1399** + server **50**/**608**，failures=0 errors=0，`01:14`）；`bash parity/verify-goldens.sh` → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**，三份 golden 的 md5 **逐字未变**（**零语料改动**，**连续第六个**：Node 侧根本没有「两条关停路径」，`cancelAllInFlight()` 零 golden 覆盖）；反向验证 **6 处 → 5 RED + 1 ⓒ**（累计 **1061 → 1067**，「跑绿先怀疑夹具」**156 → 158**：`M01` 第一版是**测试面选窄**、`M04` 是**真无观测点**；详见 §7.2 与 `03-parity-testing.md` **§3.45**、台账 **#284**）；⚠ **真机复验待用户重打包**（沙箱禁绑端口、也发不了真 SIGTERM）⇒ 步骤见 `../V9-host-runbook.md` **§5.1**：那行日志 `grep -c` 应为 **1**（V8f 之前是同一毫秒的 **2**），且**关停墙钟不再翻倍** |
| **V8g** ✅**已交付**（⚠ 原计划里没有这一批，也**不是用户报的**：是跑 **V8f 收尾门禁**时撞出来的**一次间歇性失败**） | **取消对 `pumpRuns()` 的原子性**：`-Dtest=VectorQaMaintenanceTest` 的 11 例挂 1 例（`stopCancelsQueuedRunsAtOnceAndNeverLaunchesThem` 报 `expected: "cancelled" but was: "queued"`、整例 **10.04 s**）。三条自证 ⇒ 判定为**一直存在的竞态**、**不许靠复跑洗绿**：单跑那 1 例 **0.379 s 全绿**、整类连跑 **10 次全绿**（≈1/11 间歇）、三份源码与 V8f 收尾**逐字节相同**（md5 / mtime 都对得上）。根因：V8f 把「**认领**」放进 `lock`、「按 `taskId` **逐个取消**」留在**锁外** ⇒ 取消**活跃**那条会让 waiter 走 `finishRun` 清掉 `runActive`，紧接着 `pumpRuns()` 把**排队**那条提起来**真启动一个子进程**；第二轮 `cancelTaskWork` 若恰好在 `job.child` 还没赋值那一刻看到它，就**只置 `cancelled`、一发 `terminate()` 都发不出去** ⇒ ① 关停期间**白起一个子进程**（真机上是孤儿，靠 worker 的父 PID 看门狗 ≤3 s 自退）② 盘上停在 `queued`（要等下次 `StartupReconciler` 收敛成 `interrupted`）③ 测试 `awaitIdle` 空转满 10 s。修法是**认领 + 取消并进同一次 `synchronized (lock)`**（可重入、段内无任何等闩动作）；⚠ `await(active.exited, KILL_WAIT_MILLIS)` 与升级 SIGKILL **刻意留在锁外**（挪进去 = **自锁**，`G02` 实测 5 红、整类 **81.32 s**）；⚠ `cancelTaskWork` **一行未动**（golden 对拍面 `routes/vector-qa.js:552`）⇒ `VectorQaJobRegistry` **1265 → 1280**、主代码 **+15 行**、**零新类 / 零新 `@Bean` / 零改 `pom.xml`**；`VectorQaMaintenanceTest` **11 → 12 例**（**零新增测试类**）：`cancellingTheActiveRunMustNotPumpTheQueuedOne` + 给 `RecordingLauncher` 加 **`signalDelayMillis` 旋钮**（发完信号**卡在调用方线程里 400 ms**）把微秒级窗口**放大成必然命中**（修前**确定性 RED**：`launches` 里真的多出排队那条 runId；修后**确定性 GREEN**）⇒ 测试 **+39 行 / +1 例** | — | V8f ✅ | ✅ **`mvn -B -o test` BUILD SUCCESS：183 类 / 2008 例**（core **133**/**1399** + server **50**/**609**，failures=0 errors=0 skipped=0，`01:16`）；`bash parity/verify-goldens.sh` → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**，三份 golden 的 md5 **逐字未变**（**零语料改动**，**连续第七个**：**Node 侧没有对位物**——单线程 ⇒ 那个取消循环**天生原子**，`cancelAllInFlight()` 零 golden 覆盖）；反向验证 **4 处 → 3 RED + 1 ⓒ**（累计 **1067 → 1071**，「跑绿先怀疑夹具」**158 → 159**；`G03` = V8f 的 `M01b` **仍 1 红** ⇒ 这次重构**没弄松** V8f 那颗钉，`G04` 去掉 `releaseClaims` 回滚是**真无观测点**、与 `M04` 同一面；详见 §7.2 与 `03-parity-testing.md` **§3.46**、台账 **#286**）；`mvn -B -o -DskipTests package` **BUILD SUCCESS**、fat jar **46260286** 字节（V8f 那版 46260269）、jar 内 `VectorQaJobRegistry.class` 的 md5 与 `target/classes` **一致** ⇒ 修复在包里；⚠ **真机复验不需要新步骤**（这一面沙箱内已确定性钉住）⇒ 重打包后照 `../V9-host-runbook.md` **§5.1** 复验 V8f 那行日志（`grep -c` 应为 **1**）；要**专门**验 V8g 就起**两条**运行（一活跃一排队）再 SIGTERM ⇒ 盘上**两条都 `cancelled`**、`pgrep -af VectorQaWorkerMain` 全程**只应看到一个** |
| **V8h** ✅**已交付**（⚠ 原计划里没有这一批，是**宿主机复验 V8f/V8g** 时撞出来的**第六条真机偏差**） | **关停日志与 logging 系统 teardown 的发生顺序**：行为面全对（12 s 内父子全退、盘上 `cancelled`+`已取消`+无 `pid` 键、零孤儿、重启 reconcile 正常），但手册 §5.1 那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个」从 stdout 里**彻底消失**（`grep -c` = **0**）、且**整个关停阶段无任何日志**。用户的两条猜测（「日志路径没走到」/「logback 没 flush」）⚠ **都被实证否证**：根因是 `logging.register-shutdown-hook` 缺省 **true** ⇒ `LogbackLoggingSystem.getShutdownHandler()`（= **`LoggerContext.stop()`**）被挂进 Spring 自己的 `SpringApplicationShutdownHook`，而那个 hook 是**三步顺序**的（① `closeAndWait` 同步关上下文、`destroyMethod` 就在这里面 → ② … → ③ 停日志系统）；V8f 的逐 job 认领让 hook 那一路**几乎总是先抢到** ⇒ `stop()` 数到 `0`、**毫秒级返回** ⇒ `context.close()` 立刻走完 ⇒ logback 先死 ⇒ hook 那一路在 **t+5 s** 才写的那行**落进死 appender**。⚠ **`V8e` 时看得见**（那时是**两行**）是因为两路各跑完整一轮、`stop()` 把 `context.close()` **阻塞了 ~10 s**：**V8f 修掉「两行」时顺手拆掉了这个副作用**。修法是把那个副作用**升格成显式契约**：`VectorQaMaintenance` 加「**关停轮次闩**」（`roundLock` + `roundLatch` + `enterRound`/`exitRound`），**后到那一路必须 join 先到那一路的完整一轮（含日志语句本身）才返回**；`enterRound()` **先换闩再 await**、`exitRound()` 的 `countDown` **刻意放在日志之后**、join **有上界** `ROUND_JOIN_MILLIS = KILL_WAIT_MILLIS * 2 + 1000` ≈ **11 s** ≪ Spring 的 **10 分钟**、join 之后**仍跑自己那一遍**（不重新打开 V8f 那个闸门洞）；⚠ **无死锁**（`cancelInFlight()` 仍**不 `synchronized`** ⇒ 后到那一路等的是 `roundLatch`、不需 `this` 监视器；`roundLock` 段内**绝不 await**）；⚠ **墙钟仍是一轮**（探针实测修前 **5.0217 s** / 修后 **5.0244 / 5.0239 / 5.0232 s**）；⚠ `VectorQaJobRegistry` **一行未改**（md5 仍 `e5edf72c…`）⇒ V8g 的锁边界全保持；⚠ **别去改 `logging.register-shutdown-hook`**（那只是掩盖）。⇒ `VectorQaMaintenance` **188 → 296**、`VectorQaLogSink` **84 → 99**、主代码 **+123 行**、**零新类 / 零新 `@Bean` / 零新依赖 / 零改 `pom.xml`**；`VectorQaMaintenanceTest` **12 → 13 例**（**零新增测试类**）：`theLatePathMustNotReturnBeforeTheShutdownLogLineIsWritten` + 给 `CollectingLogs` 加两个旋钮（`enteredShutdownLine` 闩 + `logDelayMillis` 延时），断的是**顺序**性质（**`stop()` 返回的那一刻**那行已在盘上；只断「最终有」的话**没有 join 也一样绿**），修前**确定性 RED**（`stop()` **0.023 s** 就返回，日志还差 400 ms）⇒ 测试 **+62 行 / +1 例** | — | V8g ✅ | ✅ **`mvn -B -o test` BUILD SUCCESS：183 类 / 2009 例**（core **133**/**1399** + server **50**/**610**，failures=0 errors=0 skipped=0，`01:06`）；`bash parity/verify-goldens.sh` → **一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**，三份 golden 的 md5 **逐字未变**（**零语料改动**，**连续第八个**：**Node 侧没有对位物**——单线程 + `console.log` 天生直达 stdout，既没有两条关停路径、也没有「框架会把日志系统停掉」这回事）；反向验证**新增 5 处 → 3 RED + 1 ⓒ + 1 ⓓ**（累计 **1071 → 1078**，「跑绿先怀疑夹具」**159 → 164**），另**重跑前批 7 处**：`H06`（= V8f 的 `M01`）/ `G01` / `M03r`（**5 红**）/ `M05r`（**6 红**）/ `G02r`（**6 红**、整类 **91.73 s**）**仍 RED** ⇒ **没弄松前两批的钉**；⚠⚠ 但 **`G03`（run 侧认领）与 `M02`（不等认领一律等活跃运行）由 RED 转 GREEN** ⇒ 按纪律查到底并登记「**变异面已消除**」（**5 → 7**）：join 把两轮**串行化**后，第二轮进来时 `runActive` 已被 waiter 清掉、子进程早已退出 ⇒ 那两个变异体**没有可观测差别**；⚠ 结论**不是**「认领变成死代码」而是「**观测点被 join 吃掉**」（认领仍承重：join 超界 / 子进程连 SIGKILL 都不理时），而钉那两种输入要花一轮 **10 s** 且与 **11 s** 上界只差 **1 s** ⇒ 会引入**间歇性**（V8g 立的硬纪律不允许）⇒ **刻意不加**；embed 侧 `H06` 仍**确定性 RED** ⇒ 机制整体仍被看守；详见 §7.2 与 `03-parity-testing.md` **§3.47**、台账 **#288**）；✅ **探针铁证**（沙箱内**真 JVM + 真 `SIGTERM`**、不绑端口）：修前 `r1` stdout `grep -c` = **0** 而旁路 trace 里 `logSink.info CALLED` **明明发生了**；修后 `r2`/`r3`/`r4` = **1 / 1 / 1**，且 stdout 那行的时间戳与 trace 里 `logSink.info RETURNED` **逐毫秒对上**；`mvn -B -o -DskipTests package` **BUILD SUCCESS**、fat jar **46260917** 字节（V8g 那版 46260286）、jar 内 `VectorQaMaintenance.class` 与 `VectorQaLogSink.class` 的 md5 与 `target/classes` **逐一相同** ⇒ 修复在包里；⚠ **真机复验不需要新步骤**（这一面沙箱内已确定性钉住）⇒ 重打包后照 `../V9-host-runbook.md` **§5.1** 复验：那行 `grep -c` 应为 **1**（V8f 之前 **2**、V8f–V8g **0**），行为面判据**不变**；⚠ 墙钟可能比 V8g 那版**多几秒**（join 把「取消」与「关上下文」串行化了），判据仍是「在 `TimeoutStopSec` 内退出」（建议 **60**） |
| **V9** | 文档同步（README + `docs/00`–`05`）、`verify-goldens.sh` 加 `vectorqa`、nginx 分组表更新、前端联调 | — | V8 | `mvn -B test` ≈1700 例全绿；`verify-goldens.sh` 23/23；前端零改动跑通全流程 |

> ✅ **V6 的开工前置已解除（2026-11-11 实测）**：worker 走 `PropertiesLauncher` ⇒
> **必须有 fat jar**，而 `04-integration-guide.md` §3 记的那 **7 个 `spring-boot-maven-plugin`
> 构件**（`spring-boot-loader-tools:3.3.5` / `spring-boot-buildpack-platform:3.3.5` /
> `maven-common-artifact-filters:3.3.2` / `plexus-build-api:0.0.7` /
> `micrometer-observation:1.12.11` / `maven-shade-plugin:3.5.0` / `plexus-utils:1.1`）
> **现已全部在本地仓库**（前六个连 jar 都在，`plexus-utils:1.1` **只需 POM**）⇒
> `mvn -B -o -DskipTests package` **完全离线** BUILD SUCCESS，fat jar
> **46019817 字节 ≈ 44 MB** / `BOOT-INF/lib` **49** 个嵌套 jar。
> ⚠ 更好的消息：**`PropertiesLauncher.class` 随默认的 `JarLauncher` 布局一起打进了 jar** ⇒
> **V6 不需要改 pom**（不必切 `<layout>ZIP</layout>`），实测
> `java -cp graph-builder-server-1.0.0.jar -Dloader.main=<主类>
> org.springframework.boot.loader.launch.PropertiesLauncher --spring.main.web-application-type=none`
> → `Started GraphBuilderApplication in 2.365 seconds`（`BOOT-INF/classes` 与 `BOOT-INF/lib`
> 都解析到了）⇒ **OQ-1 的实现风险归零**；「父死子亡」那半个问题也已拍板（**worker 侧父 PID 轮询 1 s + 父进程 `addShutdownHook`** 双保险，见 §5 D1 的进程表与 §12 OQ-1）⇒ **V6 不再有未决项**。
>
> ✅ **V6 已交付（2026-11-12）**，上面这段前置注记**全部兑现**，另有三条**实测修正**：
> ① fat jar 实测 **46162963 字节**（上文那 46019817 是 V6 开工前的旧构建，中间 `VectorQaWorker`
> 等五个类进了 `BOOT-INF/classes`），`BOOT-INF/lib` 仍 **49** 个；
> ② **fat jar 的判据必须往 jar 里看一眼**——只看「单个条目 + `.jar` 后缀」会被 surefire 的
> `surefirebooter*.jar` 骗过（它会拼出一条 `ClassNotFoundException` 的命令），
> 实测判据是**三条同时成立**，见 `springBootFatJar` 与台账 **#265**；
> ③ **双保险只交付了 worker 那一重**：父进程侧的 `addShutdownHook` **归 V7b** 的
> `VectorQaJobRegistry`（hook 要知道「哪些运行还活着」，装在 launcher 里就得挂一张静态活表；
> ⚠ **实测 V7 没做**，最终由 **V8b** 落地、且落点挪到 `VectorQaMaintenance`），
> 且退出用的是 `Runtime.halt(2)` 而**不是** `System.exit(2)`（`System.exit` 会跑 shutdown hook、
> 可能被卡住，而「父死子亡」的全部意义就是不留孤儿）⇒ 见 §5 D1 的**偏差 ②**与 §12 的 OQ-1。
> ⚠ 真 fork 冒烟**四种形态已实测**：fat jar + `PropertiesLauncher` + `env -i` 清空环境 ⇒ **0**、
> exploded classes 朴素 `-cp` ⇒ **0**、SIGTERM ⇒ **143**（且盘上停在 `running`）、
> 父死子亡 ⇒ **2**；复现命令五条在 `04-integration-guide.md` **§8.1**。
> ⚠ **两条遗留**：`mvn spring-boot:run` 形态**没跑**（沙箱禁绑端口，命令已写进 §8.1 ⑤）、
> 配置口 `graph-builder.vector-qa.worker.jvm-args` **延到 V7**（见 §5 D1 的**偏差 ③**）。

**顺序理由**：先地基（V1/V2）后数值（V3/V4），先 core 后 server；worker（V6）排在 checks 之后
（它只是 checks 的进程包装）；端点拆成只读（V7a）与写（V7b）两批，
因为写端点依赖队列与子进程，而只读端点可以先独立跑通并让前端提前联调报告页。

---

## 10. 与现有软件的配合（切换与回滚）

### 10.1 网关

```nginx
# vector-qa：整条前缀一次切到 Java（不可与 Node 双跑，理由见 §10.2）
location /api/vector-qa/ { proxy_pass http://JAVA_UPSTREAM; }
# 上传 20MB：这条前缀的 client_max_body_size 要单独放开
#   （Node 侧上限是请求体 20MB，base64 后正文会更大，建议 32m）
```

切完之后，Node 进程只剩 `/api/graph-builder/**` 的兜底（`builder-agent` 转发随台账 **#297**
的对话建图移除一并下线，SSE 审核已在 Java 的 `POST /api/org-graph/audit-stream`）；
如果 vector-qa 是它**唯一**还在提供的能力，就可以整体下线 Node
（但 `startVectorQaMaintenance` 的 prune 职责随之落到 Java 的 `VectorQaMaintenance`）。

### 10.2 ⚠ 为什么必须「整条前缀一次切」（✅ 已确认接受，见 §0 C1）

`GET /tasks` **每次调用都会惰性 `prune()`**，而 `prune` 的跳过条件 `isBusy(taskId)`
只认**本进程**的作业表。两个实现并行时：

- Node 不知道 Java 正在跑某个任务 ⇒ 一旦它过期（`createdAt + 7 天`），
  Node 会把**整个任务目录删掉**，Java 的子进程正在读的 `texts.json` / `vectors.f32` 直接消失；
- 反向同理。

TTL 7 天让这个窗口很窄，但后果是「任务凭空消失且无法复现」⇒
**vector-qa 前缀不接受逐端点灰度**，与 `/api/org-graph/*` 的分组灰度口径**不同**。
真要灰度，只能按**数据目录**隔离：给 Java 配一个独立的 `VECTOR_QA_DATA_DIR`
（代价是历史任务不可见），验证完再把目录指回共享路径并一次性切换。

### 10.3 数据与历史任务

- Node 默认根：`process.env.VECTOR_QA_DATA_DIR || <repo>/data/vector-qa/tasks`。
- Java 默认根：`<graph-builder.data-dir>/vector-qa/tasks`（可用同一个环境变量覆盖）
  ⇒ **指向同一份卷即可无缝接管历史任务**：目录布局、ID 正则、`task.json` 结构都不变。
- 接管瞬间，所有「进行中」的作业（`embedding` / `queued` / `running`）会被
  `reconcileTask` 改成 `interrupted`，前端显示「服务重启了，可以从断点重试」——
  这是 Node 本来就有的语义，**不是回归**。
- 向量化的断点目录 `embed-partial/seg-*.json` 同样能被接管（`segmentHash` 口径一致 ⇒ 命中续跑）。

### 10.4 回滚

- 把 `location /api/vector-qa/` 指回 Node 即可，**数据目录两边同构、无需迁移**。
- Java 侧留下的 `runs/run-*.json`（含 `interrupted` 状态与残留 `pid` 字段）Node 也能读：
  两边的 `reconcileTask` 是同一套逻辑。
- ⚠ 回滚**不要**按状态码触发（`02-api-contract.md` 已有这条纪律）：vector-qa 也没有 501 出口，
  除了「宿主排除 POI 且没注册 `WorkbookReader`」时上传端点的那一处**条件性** 501。

### 10.5 宿主装配

- 新增 4 个 `@Bean`（`WorkbookReader` / `VectorQaWorkerLauncher` / `VectorQaService` /
  `VectorQaMaintenance`），全部 `@ConditionalOnMissingBean` ⇒ `@Bean` 总数 **19 → 23**。
- POI 缺席时 `WorkbookReader` 整体退避（`@ConditionalOnClass`），服务照常启动，
  上传端点用 `NotPorted.capability` 返回 501「缺少运行期能力：宿主未注册 `WorkbookReader`」。
- 宿主禁止 fork 时注册 `InProcessVectorQaWorker`（两条退化见 §5 D1）。
- 想换存储（对象存储 / 数据库）时覆盖 `VectorQaStore`——但要注意 `worker` 是
  **另一个进程**，它只认文件系统路径 ⇒ 换存储时必须同时换 `VectorQaWorkerLauncher`
  （或改用 in-process 模式）。这条要写进 `04-integration-guide.md` §4。

---

## 11. 新增配置项

前缀 `graph-builder.vector-qa`。**新增配置项必须同步改 `application.yml`**
（遗留收口轮 §7 #145 的教训：只写文档不写 yml，「环境变量已对齐」就是空头承诺）。

| 配置项 | 环境变量 | 默认值 | Node 对应 |
| --- | --- | --- | --- |
| `vector-qa.data-dir` | `VECTOR_QA_DATA_DIR` | `<data-dir>/vector-qa/tasks` | 同名 env（默认 `<repo>/data/vector-qa/tasks`） |
| ~~`vector-qa.body-limit-bytes`~~ ❌**V7 没开放** | — | — | ⚠ **据实修正**：`MAX_BODY_BYTES` 在 Java 侧仍是**硬编码常量**（`VectorQaRouter.MAX_BODY_BYTES = 20 * 1024 * 1024`），因为它被 `routeSources.route.maxBodyBytes` **机械抽取进 golden 逐字比**——开放成配置会让「配置值」与「golden 里的 Node 源码字面量」变成两个事实来源。要改就改常量 + 刷 golden |
| ~~`vector-qa.ttl-days`~~ ❌**V7 没开放** | — | — | ⚠ **据实修正**：`TTL_MS` 仍是常量（`VectorQaStore.TTL_MS`，A 段的 `ttlMsIsSevenDays` 钉住）。§0 C6 那个「`0` = 永不清理」的新增能力**没有做**——它是 Node 没有的行为，做了就多一条分叉面；宿主真要「不清理」，把 `data-dir` 指到一个只读挂载上即可（`prune` 删不掉就打一行 error 日志、不影响请求） |
| ~~`vector-qa.prune-interval-millis`~~ ❌**V7 没开放** | — | — | ⚠ **据实修正**：`VectorQaMaintenance.PRUNE_INTERVAL_MS = 60L * 60 * 1000` 仍是常量。理由同上（`routeSources.route.pruneIntervalMs` 逐字比 Node 源码） |
| ~~`vector-qa.page-size` / `vector-qa.max-page-size`~~ ❌**V7 没开放** | — | — | ⚠ **据实修正**：两个都是 `VectorQaService` 的常量，且被 `routeSources.route.pageSize` / `route.maxPageSize` 逐字钉住 |
| `vector-qa.worker.jvm-args` | `VECTOR_QA_WORKER_JVM_ARGS` | `-Xshare:auto -XX:TieredStopAtLevel=1` | — （Node 侧**没有对应物**：`spawn(process.execPath, …)` 不吃 JVM 参数）。⚠ **据实修正**：缺省值里**没有 `-Xmx1g`**——§0 C3 那个「堆默认 1g」的决定**没有落进缺省串**，因为 fork 出来的子进程会继承宿主的堆策略，硬塞 `-Xmx1g` 反而会在大任务上 OOM；要限堆的宿主自己配这个键（`application.yml:95`）。✅ **V6 已落地、V7 由 `ServerConfigurationWiringTest` 钉住绑定** |
| `vector-qa.worker.kill-wait-millis` | `VECTOR_QA_KILL_WAIT_MILLIS` | `5000` | `routes/vector-qa.js:32` 的 `KILL_WAIT_MS`（**Java 开放为配置**）。⚠ 与上面三条不同，这一条**真的开放了**：它是部署环境的函数（容器里 SIGTERM 的宽限期由平台定），不是语义常量 ⇒ `routeSources.route.killWaitMs` 比的是 **Node 源码字面量**、Java 侧的值可以另配 |
| `vector-qa.embedding.*` | 复用既有 `llm.provider-keys.*` | — | `tools/embedding-service` 的同一套 env（**不新增**） |

⚠ 类型口径沿用既有偏离 #92：非数字的端口/批量在 Node 是静默回落，
在 Java 是 **Spring 启动阶段失败**（`Failed to bind properties`）。

---

## 12. 风险与开放问题

| # | 风险 / 问题 | 影响 | 缓解 |
| --- | --- | --- | --- |
| ~~R1~~（**已关闭**） | SheetJS 的 AOA 口径（`!ref` 范围、`defval`、四层首字节分发） | 表头/行数差一格 ⇒ 配置建议、抽取、预览全线偏 | ✅ **B、C 两段均已关闭**：**C 段（csv）V2a** 87 例 golden + 46 处反向验证；**B 段（xlsx）V2b** 40 例 golden + 26 处反向验证（25 RED + 1 ⓒ）⇒ golden B/C 段 ~~60~~ → **149 例**。`SheetJsGrid` 提取后 **2D-2 的 docparse golden md5 逐字节未变**（`verify-goldens.sh` 实跑）。⚠ 原估两条前提都错了：① 「csv 走 `raw:false` + SSF」——SSF 两条通道都不参与（**#229**）；② 「四层首字节分发」——实际是**两条通道各有一套**（`readCsv` 走 `bstrify` 之后的字节、`readWorkbook` 走**原始**字节 ⇒ `0xD0/0xFF/0x89` 三支只在后者可达，**#230**）。剩余风险降级为「**宿主升级 xlsx 依赖**」，靠 **35 条机械抽取串**（core 19 + server 16）当早期信号 |
| ~~R2~~（✅ **已关闭**） | fork JVM 在 fat jar 场景的 classpath | 运行作业起不来 | ✅ **已定：`PropertiesLauncher`**（§0 OQ-1），且 ✅ **构建前置已实测解除（2026-11-11）**：那 7 个 `spring-boot-maven-plugin` 构件全在本地仓库 ⇒ `mvn -B -o -DskipTests package` **离线**出 **44 MB** fat jar（`BOOT-INF/lib` 49 个嵌套 jar）；⚠ `PropertiesLauncher.class` **本来就在** `JarLauncher` 布局的 jar 里 ⇒ V6 **不需要改 pom**。✅ **V6 已交付、本条据此彻底关闭**：真 fork 冒烟**四种形态已实测**（fat jar + `PropertiesLauncher` + `env -i` 清空环境 ⇒ 退出码 **0** / exploded classes 朴素 `-cp` ⇒ **0** / SIGTERM ⇒ **143** 且盘上停在 `running` / 父死子亡 ⇒ **2**），复现命令在 `04-integration-guide.md` §8.1。⚠ 两处实测修正：① **判据要往 jar 里看一眼**（只看「单个 jar」会被 surefire 的 `surefirebooter*.jar` 骗过，台账 **#265**）；② `mvn spring-boot:run` 那**第三种形态没跑**（沙箱禁绑端口）⇒ 属**遗留**，命令已写进 §8.1 ⑤。⚠ 原先要求的「三种形态」原文：fat jar / exploded（IDE）/ `mvn spring-boot:run`（⚠ 本条**只剩冒烟**、不再有构件风险） |
| ~~R3~~（✅ **已关闭**） | `EXACT_PAIR_LIMIT = 30_000_000` 的近似分支造不出真实语料 | 近似分位数与直方图可能对不上 | ✅ **V3b-4 已关闭**：生成器把 `checks.js` **复制一份**、只把 `const EXACT_PAIR_LIMIT = 30_000_000;` 换成 **3**（写盘前先 `includes` 断言原文存在，防止静默失配）后 require 这个副本 ⇒ golden 多出一组 `checksWithLimit` 例，Java 侧走 `runChecks` 的**五参重载**接住 ⇒ **exact 与近似两条分支都有 golden**（`runChecksDistributionApproximate` 走抽样 + `makeFineHistogram` 反查，`runChecksExactPairLimitBoundary` 把阈值取成**恰等于** `interCount` 的边界值）。⚠ 关闭过程连带暴露一处**编码盲区**：`rate` 的零除保护（`evaluated ? misses/evaluated : null`）在 `JSON.stringify(NaN)` 与 `Json.jsNumber(NaN)` **都折成 `null`** ⇒ golden 逐字比抓不住，改由 Java-only 断言 `rateIsNullWhenNothingEvaluated` 钉对象层（台账 **#253**）。此前 V3a 已把阈值表达式机械抽取成 `exactPairLimitSource`、`HIST_BIN` / `HIST_BINS` / `FINE_BINS` / `FINE_SCALE` 四个常量已进 `checksConstants` 例并被变异体钉住，exact 分支的分位数与直方图本体也已用 F 段 55 例逐值对拍 ⇒ 变异体 **R34 / R35 / R36**（阈值 `+1` / 近似分位数 / 反查直方图）**全 RED**。⚠ 至此 §12 的**数值面 R 项全关**（R1 / R2 / R3 / R7），余下 **R5 / R6 / R8** 属**内存、prune 双跑与前端轮询**，都要等 V7 的路由与作业层落地才能验 |
| R4（**已关闭**） | 多副本部署 | — | ✅ **已定：单副本**（§0 OQ-2）。`04-integration-guide.md` §6.2 要补一行「vector-qa 不接受多副本，与 org-graph 的写路径约束同源但更严」 |
| R5 | 20MB base64 上传的内存峰值（String + byte[] 双份，≈ 40–60MB/请求） | 并发上传可能 OOM | 与 Node 口径一致（Node 也是全量 Buffer），但要给宿主 `-Xmx` 建议 + 网关侧限并发；不改成流式（会偏离 Node 的「超限后不再缓存」语义） |
| R6 | prune 双跑（§10.2） | 任务目录被对方进程删掉 | 整条前缀一次切；或按数据目录隔离灰度 |
| R7 | `Math.round` 返回 long、`-0.0`、`Float64Array.sort` 的 NaN 次序 | 分数末位或排序翻面 | ✅ **已关闭**（**V3a 关掉前两条 + V3b-1 关掉第三条**；⚠ 标记原为 🟡，V3b-4 复核时翻正）：§6 的 6/7 两条已由 F 段专门放例钉死（`round4` 走 `JsNumbers.round` 返 `double`、18 行表含 `-0` 与 `1e21`；`-0.0` 在**入参**侧靠 `jsnum` 记成 `"-0"`、在**出参**侧靠 `outnum` 折成 `"0"`，两侧都有例；`normalizeVector` 的零范数分支、`cosineOfRows` 的 `NaN` 传播均已对拍）。✅ **第三条已由 V3b-1 关掉**：`rankIds` 的比较器 NaN 行为由 G0-③ 段专门放例钉死——`rankIdsAggregateKZero`（`aggregateK = 0` 配 `topkMean` ⇒ score 全 NaN，`Array.prototype.sort` 把 **NaN 比较结果当 `+0`** 且**稳定** ⇒ 顺序保持插入序）、`judgeNaNScoreIsWrong` / `judgeNaNBothSides`（NaN 两个比较都假 ⇒ 落**误判**）、`judgeVoteModeNaNScoreFallsToMax`（`compareFor('vote')` 的 `\|\|` 在 **NaN** 上也要短路到 `max` 之差）、`rankIdsNegativeZeroScore`（`-0` 保号）；变异 C13（比较器换 `Double.compare`，NaN 会被当成「最大」）与 C14（`\|\|` 写成 `!= 0`）都 **RED**。⚠ `topList` 自己不排序（只 `slice`），所以「排序稳定性」这条只落在 `rankIds` 上 |
| R8 | 前端轮询节奏不变（`activity` / `progress` 字段必须始终存在，哪怕是 `null`） | 前端进度条卡死或报错 | L 段 golden 逐字段比「键存在性」，不只比值 |
| ~~R9~~（✅ **V8b 已关闭**） | 宿主重启 / `systemctl stop` 时 fork 出来的计算子进程**变孤儿**（或被容器的 SIGTERM 顺手打断），盘上停在 `status:"running"` | 灰度期看起来像 Java 版「挂了个任务不结束」，要等下次 `GET /tasks` 的 reconcile 才收敛；孤儿进程还白吃 CPU 与 `-Xmx1g` 的堆（⚠ V6 只交付了 worker 侧那一重保险，父进程侧从 V6 起一直记着「归 V7b」而 **V7 实测没做**） | ✅ **V8b 已装**：`VectorQaMaintenance.start()` 装 `vector-qa-shutdown` hook、`stop()` **先取消作业**再关定时器 ⇒ `destroyMethod` 与 JVM hook **两条路都覆盖**；取消走 `VectorQaJobRegistry.cancelAllInFlight()`（SIGTERM → 等 `kill-wait-millis`（缺省 **5000**）→ SIGKILL），排队的**立刻**落终态 `cancelled`。⚠ 三条运维约束：① systemd 的 `TimeoutStopSec` 要 **> 10 s**（SIGTERM 等 `kill-wait-millis` 5 s + 升级 SIGKILL 后再等 5 s；⚠ 两条队列都是**全局串行**的 ⇒ 同时至多**一个**计算子进程，**不是** 5 s × N），建议 **60**，否则 systemd 会在 hook 跑完之前把整个进程组 `SIGKILL` 掉 ⇒ 又变回孤儿；② **`kill -9` 打给父进程时 hook 不会跑**，此时靠 worker 侧轮询父 PID（**1 s**）退出（**2**）、盘上由下次 reconcile 收敛成 `interrupted`（Node 同语义，**不是回归**）；③ 宿主若**覆盖** `vectorQaMaintenance` Bean（把清理交给平台定时任务），就**连关停保险一起顶掉了** ⇒ 平台必须自己保证收干净子进程（`04-integration-guide.md` §4）。⚠ **真机验证仍属 V9 遗留**（`../V9-host-runbook.md` §5、`04-integration-guide.md` §8.3）；单测面见 `03-parity-testing.md` §3.40 |
| ~~**R10**~~（✅ **V8d 已关闭**；用户已拍板**同源部署**） | 原风险：**跨域前端的浏览器真预检在 Java 侧是 403**（台账 **#277**）——带 `Origin` + `Access-Control-Request-Method` 的 `OPTIONS` 被 Spring 的 `AbstractHandlerMapping` 换成 `PreFlightHandler`、由插在**第 0 位**的 CORS 拦截器答 **403 `Invalid CORS request`**（工程里没有任何 `CorsConfiguration` / `@CrossOrigin`），而 Node 对同一发是 **204 + 三条 CORS 头** | 原影响：**只在跨域部署时发生**——预检失败 ⇒ 浏览器**根本不发**真请求 ⇒ 前端看到「所有 vector-qa 调用都失败」而服务端一条业务日志都没有（很难查）。⚠ **同源部署本就不受影响**（nginx 同时发前端 + 代理 `/api`，浏览器不发预检）⇒ 用户拍板同源后这条风险的影响面已经归零 | ✅ **V8d 按原推荐的第②条路落地**：新增只拦 `/api/vector-qa/**` 的 `server/web/VectorQaOptionsFilter`（**108 行**，第 **27** 个 `@Bean @ConditionalOnMissingBean` ⇒ `@Bean` **26 → 27**、覆盖点 **24 → 25**），在进 `DispatcherServlet` **之前**把 `OPTIONS` 交回 router ⇒ **带不带 `Origin` 都是 204 + 那三条头**，与 Node 逐字相同（另一条路「注册 `CorsConfiguration`」刻意**没走**：那会是 **200** + 多出 `Vary` / `Access-Control-Max-Age`）。⚠ 同源 ⇒ **不需要**配 allowed origins（那三条是 golden 里的固定值）。⚠ 顺带修掉同一次冒烟撞出的**另一半**：不带 `Origin` 的 `OPTIONS` 原先也被 Spring 的 `HttpOptionsHandler` 截胡成 **200 + `Allow`**（台账 **#279**）。回归钉 `VectorQaOptionsFilterTest`（**9 例**）+ `crossOriginPreflightNeverReachesDispatch`（现在钉「Spring 那一层的原始行为」= Filter 被摘掉 / 被宿主覆盖时的**报警器**）；⚠ **宿主若覆盖 `vectorQaOptionsFilter`，这一发会退回 200 + `Allow`** ⇒ 见 `04-integration-guide.md` §4 与 `../V9-host-runbook.md` §10 |
| ~~OQ-1~~（**已定**） | fat jar 下 fork 的 `-cp` | — | ✅ `PropertiesLauncher`（§0）——**classpath 那半个问题已实测关闭**（2026-11-11：fat jar 离线可出、`PropertiesLauncher` 随 `JarLauncher` 布局自带、`-Dloader.main` 实测能起 Spring 上下文）。✅ **「父死子亡」那半个问题也已拍板（2026-11-11）**：worker 启动时抓住父 `pid` 与 `startInstant`，之后每 **1 s** 轮询 `ProcessHandle.of(ppid)`（为空 / `!isAlive()` / `startInstant` 变了即**判死**，退出码对齐 Node 的 `disconnect`），父进程侧保留 `addShutdownHook` → SIGTERM → 5 s → SIGKILL 双保险（§5 D1）⇒ **本行彻底关闭**。⚠ **V6 已交付（2026-11-12），据实补三条实测修正**：① **退出用的是 `Runtime.halt(2)` 而不是 `System.exit(2)`**——`System.exit` 会跑 shutdown hook、可能被卡住，而「父死子亡」的全部意义就是**不留孤儿**；② **双保险只交付了 worker 那一重**，父进程侧的 `addShutdownHook` **归 V7b** 的 `VectorQaJobRegistry`（hook 要知道「哪些运行还活着」，装在 launcher 里就得挂一张静态活表），见 §5 D1 的**偏差 ②**（⚠ **实测 V7 没做** ⇒ 由 **V8b** 落地，落点挪到 `VectorQaMaintenance`，取消动作复用 `VectorQaJobRegistry.cancelAllInFlight()`）；③ **看门狗必须启动时一次性抓 `ParentRef(pid, startedAt)`**——父死后本进程立刻被 reparent 到 PID 1，事后再问 `parent()` 恒拿到 init（永远活着）⇒ 每轮重问的话看门狗**永不触发**，这是反向验证逼出的一处**真修**（台账 **#263**）。⚠ 真 fork 冒烟**四种形态已实测**（fat jar + `env -i` ⇒ **0** / exploded ⇒ **0** / SIGTERM ⇒ **143** / 父死子亡 ⇒ **2**），`mvn spring-boot:run` 那一种**没跑**（沙箱禁绑端口）⇒ 属遗留，命令在 `04-integration-guide.md` §8.1 ⑤ |
| ~~OQ-2~~（**已定**） | 跨进程队列 | — | ✅ **不做**，单副本部署（§0） |
| ~~OQ-3~~（✅ **已交付**） | Node 的 54 个既有测试 | — | ✅ **只当行为清单勾选**（§0 C8）：**V8 已交付对照表 ⇒ 见 §7.4**（54 行、逐条给出段名与代表例名，不复刻测试代码；**54 条全部有承接、0 条缺口**，表里引用的 **247** 个例名已逐个核对确实存在于三份 golden 的键集里） |
| ~~OQ-4~~（**已定**） | `VectorQaStore` 的存储介质 | — | ✅ **本地卷 / NFS**（§0 C7），不接对象存储；`VectorQaStore` 仍留 Bean 覆盖点，但覆盖成对象存储时**必须同时换 worker 启动方式**（§10.5） |
| ~~OQ-5~~（**已用实测数据关闭**） | worker 堆上限与最大任务规模 | — | ✅ 堆默认 **`-Xmx1g`**（§0 C3）。**规模已实测**（§7.1b）：本机那份真实任务是 373 ID / 943 去重文本 / dim 1024 ⇒ `U` 只有 7.4MB、两两对 444,153（离 30M 阈值差 67 倍，走 exact 分支）⇒ 1g 有 **两个数量级**的余量。仍保留两条兜底：① worker 非零退出/OOM 翻译成可读错误（含 stderr 最后一行）；② 30M 近似分支靠机械抽取阈值 + 变异体验证（R3） |
| ~~OQ-6~~（**已定**） | 宿主是否包含 POI | — | ✅ **宿主引入 `poi-ooxml:5.3.0`**（§0 C2）⇒ 上传端点开箱可用；`@ConditionalOnClass` 退避 + `NotPorted.capability` 仍保留作防御 |
| ~~OQ-7~~（**已定**） | CORS 归属 | — | ✅ **Java 保留 Node 那三条头**（§0 C5）⇒ 变成一条部署约束：**网关不得在 `/api/vector-qa/` 上重复注入 CORS 头**，写进 `04-integration-guide.md` §5.3 |
| ~~OQ-8~~（**已定**） | TTL 自动删目录 | — | ✅ 保留 7 天语义 + **新增 `ttl-days=0` = 永不清理**（§0 C6，属 Java 超集，实现时登记为新偏离） |

---

## 13. 交付定义（DoD）

1. ✅ **V7 已达成**：19 个端点全部实现，**0 个无条件 501**（唯一可能的 501 是 POI 缺席时的那一处条件性出口——`WorkbookReader` 用 `ObjectProvider` 收口，缺席时上传类端点给 501 `ORG_GRAPH_NOT_PORTED`）。**端点数 0 → 19**、`@Bean` **20 → 26**、Bean 覆盖点 **18 → 24**。
2. ⚠ **部分达成、真机联调仍是遗留**：Java 侧已用 **L 段 182 例**逐字节钉住 19 个端点的**全部响应形状、响应头与错误壳**（前端 39 个 interface 的产出面在 §3.4 已逐条核对），但「**真前端点一遍全流程**」需要宿主机上同时跑 Node 前端与 Java 服务 ⇒ 沙箱里做不了，记为遗留（清单见 `04-integration-guide.md` §8.2）。
3. ✅ **V7/V8/V8b/V8c/V8d/V8e/V8f/V8g/V8h 之后实测 2009 例 / 183 类，双双超出原估上沿**（原估 ≈1835 例 / ≈186 类；V6 之后是 1756 例 / 175 类——
   core **132** 类 / **1390** 例 + server **43** 类 / **366** 例；**V7 净增 3 个测试类 / 205 例** ⇒
   core **133** 类 / **1398** 例 + server **45** 类 / **563** 例；**V8 又净增 7 例**（补断言）
   ⇒ core **133** 类 / **1399** 例 + server **45** 类 / **569** 例 = **1968 例 / 178 类**；
   **V8b 净增 1 个测试类 / 9 例**（`VectorQaMaintenanceTest`，Java-only）
   ⇒ core **133** 类 / **1399** 例 + server **46** 类 / **578** 例 = **1977 例 / 179 类**；
   **V8c 净增 1 个测试类 / 6 例**（`VectorQaControllerMappingTest`，Java-only）
   ⇒ core **133** 类 / **1399** 例 + server **47** 类 / **584** 例 = **1983 例 / 180 类**；
   **V8d 净增 1 个测试类 / 9 例**（`VectorQaOptionsFilterTest`，Java-only）
   ⇒ core **133** 类 / **1399** 例 + server **48** 类 / **593** 例 = **1992 例 / 181 类**；
   **V8e 净增 2 个测试类 / 13 例**（`ContentTypeWriterTest` **9** + `VectorQaLogSinkTest` **4**，都 Java-only）
   ⇒ core **133** 类 / **1399** 例 + server **50** 类 / **606** 例 = **2005 例 / 183 类**；
   **V8f 净增 0 个测试类 / 2 例**（给 `VectorQaMaintenanceTest` 补两颗**并发交错**钉，**9 → 11**，Java-only）
   ⇒ core **133** 类 / **1399** 例 + server **50** 类 / **608** 例 = **2007 例 / 183 类**；
   **V8g 净增 0 个测试类 / 1 例**（给同一个类补一颗**取消原子性**钉，**11 → 12**，Java-only）
   ⇒ core **133** 类 / **1399** 例 + server **50** 类 / **609** 例 = **2008 例 / 183 类**；
   **V8h 净增 0 个测试类 / 1 例**（给同一个类补一颗**关停日志的发生顺序**钉，**12 → 13**，Java-only）
   ⇒ core **133** 类 / **1399** 例 + server **50** 类 / **610** 例 = **2009 例 / 183 类**；
   ⚠ V4 与 V5 的「1738 例」是**同数不同构**：core 1374→**1380**、server 364→**358**，后者是 `NodeParityTest` 的 6 例
   因工作区外的 `/lqh/code/graph-builder/data` 已不存在而**整类自跳过**，V6 仍是 **0** 例，详见 §7.3），
   `bash parity/verify-goldens.sh` **23/23** 逐字节相同（本机实跑「一致 **23** · 漂移 **0** · 生成器失败 **0** · 跳过 **4**」；
   V2b 起 `vectorqa` 那一条写两份输出、**V7 起写三份**；V3a…V6 与 **V7 / V8 / V8b / V8c / V8d / V8e / V8f / V8g / V8h** 都不新增生成器条目，
   core 门禁 md5 **逐字未变**仍是 `5f80e76f7b56b82921fd5d0ed1edbae2`（**923 例 / 1743187 字节**），
   server workbook 那份仍 **40 例 / 28940 字节**、md5 `ae45e633a364d398a2b2147e53cbb594`，
   **V7 新增的 routes 那份 182 例 / 471825 字节**、md5 `b70b488032ccd063d1d799c7241624e6`）。
4. ✅ **已达成**：反向验证 **≥60 处**，每处 RED 或给出等价证明
   （**V1a+V1b+V2a+V2b+V3a+V3b-1+V3b-2+V3b-3+V3b-4+V3b-5+V4+V5+V6+V8+V8b+V8c+V8d+V8e+V8f+V8g+V8h 已累计 1078 处**：
   14 + 24 + 46 + 26 + 46 + 93 + 57 + **96** + 74 + 89 + **115** + **118** + **130** + **92** + **17** + **4** + **8** + **12** + **6** + **4** + **5** = **1076**，
   再加上 V8h 重跑前批时**由 RED 转 GREEN** 而登记的 **2 处**「变异面已消除」= **1078**
   = **1023 RED + 38 条可证明等价（ⓒ）+ 9 条不可达/无观测点的防御分支（ⓓ）+ 7 处「变异面已消除」
   + 1 处变异体自身编译不过**，
   「跑绿先怀疑夹具」累计 **164**，见 §7.2 与 `03-parity-testing.md` §3.38 / §3.39 / **§3.40** / §3.41 / **§3.42** / **§3.43** / **§3.44** / **§3.45** / **§3.46** / **§3.47**。
   ⚠ **V8 的 92 处是「纯验证批」**：**零语料改动**（三份 golden 的 md5 逐字未变）、
   **净增 7 条断言**（`1961 → 1968` 例、测试类仍 **178** 个）+ **1 个包内 seam**
   （`VectorQaDetailRows.jsonValue`）+ **1 处根因修**（`InProcessVectorQaWorker.alive()`
   的竞态，V6 就带着、被 V8 的「假 RED」暴露）。
   ⚠ V8 新立**两条纪律**：「**测试面纪律**」（`GREEN` 先怀疑测试面选窄了、再怀疑夹具）
   与「**跑红也要先怀疑夹具**」（一条 RED 必须能说出是哪个断言、为什么这个变异会让它红）。
   ⚠ **V8b 的 17 处打在「父进程关停面」**（`VectorQaMaintenance` + `VectorQaJobRegistry.cancelAllInFlight()`）
   → **15 RED + 2 处变异面已消除**：那条 GREEN（`M07`「去掉『只取消一次』的闸门」）的处置
   **不是补断言、也不是判 ⓒ**，而是**把被变异的那段代码删掉**（`cancelAllInFlight()` 天然幂等，
   闸门没有收益、反而会让两路之间新排进来的作业**永远没人取消**）⇒ **新立 GREEN 的处置次序**：
   先问「这段代码能不能干脆不要」，再考虑「补一条断言把它钉住」。
   ⚠ V8b 还撞出一条与 V8 `alive()` **同族的竞态**并立下判据：`finished` = 「已经开始收尾」、
   `exited` = 「收尾完了（含落盘）」⇒ 要等**盘上终态**必须等**闩**、不能看标志。
   ⚠ 关停面**不进 golden**（Node 侧没有对位物）⇒ 零语料改动、三份 md5 逐字未变；
   **真机 `kill -TERM` / `kill -9` 未验**，属 V9 遗留（`../V9-host-runbook.md` §5）。
   ⚠ **V8c 的 4 处打在「Spring 注册路径面」**（`VectorQaController` 一个源文件）→ **4/4 RED**：
   `M01` 改回 V7 的双前缀写法（**6 红**）/ `M02` 去掉 `""`（**1 红**）/ `M03` 降级 `/*`（**3 红**）/
   `M04` 删类级（**2 红**）。⚠ 注册面**也不进 golden**（Node 侧没有对位物）⇒ 零语料改动、
   三份 md5 逐字未变；⚠ **它修的是一条真机上才暴露的 bug**（V9 冒烟第①步），
   而**既有 1977 例一条都照不到**（都直接构造 `VectorQaHttpRequest`、绕开了 Spring 的派发）
   ⇒ **新立纪律「注册面也是被测面」**（台账 **#276**、`03-parity-testing.md` **§3.41**）。
   ⚠ 顺带登记一条**未关闭的已知分歧**：跨域真预检在 Java 侧是 **403**、Node 是 **204**
   （台账 **#277**、§12 的 **R10**）⇒ **同源部署不受影响**，跨域则要新开一批加 `Filter`
   （✅ **这条已由 V8d 关闭**，见下面那段）。
   ⚠ **真机复验未做**，属 V9 遗留（`../V9-host-runbook.md` §6）。
   ⚠ **V8d 的 8 处打在「Servlet 派发面」**（`VectorQaOptionsFilter` / `VectorQaController` /
   `VectorQaRouter` / `GraphBuilderServerConfiguration` 四个源文件，`ran=31`、跑了两轮）→ **8/8 RED**：
   `M01` `shouldNotFilter` 恒 `false`（**1 红**）/ `M02` 去掉「必须是 `OPTIONS`」那一半（**1 红**）/
   `M03` 命中后永远交回 chain（**4 红**）/ `M04` 改 router 里那条头的值（**3 红，三个测试类都红**
   ⇒ **坐实「委托而不是抄一份」**）/ `M05` `body` 不再恒 `null`（**1 红**）/
   `M06` 去掉 `@ConditionalOnMissingBean`（**1 红**）/ `M07` `underPrefix` 放宽（**1 红**，
   ⚠ **只有直断那颗钉子红**、循环那层照不到）/ `M08` 去掉裸前缀那一支（**3 红**）。
   ⚠ 派发面**也不进 golden**（那三条头 Node 侧有对位物、V7 已移植；「谁在哪一层答」没有）
   ⇒ 零语料改动、三份 md5 逐字未变（**连续第四个**）；⚠ **它修的是宿主机复验 V8c 时撞出的第二条真 bug**
   （冒烟第②步 `OPTIONS` 拿到 **200 + `Allow`**），而**既有 1983 例一条都照不到**——
   V8c 那个夹具只起 `RequestMappingHandlerMapping`、**没有** `DispatcherServlet`，
   且 `getHandler` 对这一发返回的**也是** `HandlerMethod`（bean 是 Spring 内部的 `HttpOptionsHandler`）
   ⇒ V8c 那条 `isInstanceOf(HandlerMethod.class)` 是**假保险**、绿了三轮，本轮一并修掉。
   ⇒ **新立纪律「注册面对了 ≠ Servlet 派发面对了」**：钉派发面必须**真起 `DispatcherServlet`**
   （台账 **#279**、`03-parity-testing.md` **§3.42**）。
   ✅ **顺带关闭 #277 / §12 R10**：Filter 跑在 Spring 的 CORS 层之前 ⇒ 带 `Origin` 的真预检也是
   **204 + 三条头**；用户已拍板**同源部署** ⇒ **不配** allowed origins。
   ⚠ **真机复验未做**，属 V9 遗留（`../V9-host-runbook.md` §6 第②步）。
   ⚠ **V6 新立一条测试侧纪律**（「**字面量纪律**」，⚠ 不占「生成器纪律 1–14」那个编号序列）：
   凡是「Java 侧独有、无机械抽取串可对」的常量，测试的期望值一律写**字面量**、
   不许引被测常量（那 23 条 GREEN 里 **11 条**是这个根因）。⚠ 上一轮这一行**漏了 V3b-3 的 96 处**
   （十项相加只有 584、与「累计 565」自相矛盾）⇒ V4 收尾时据实补上；
   ⚠ **V5 起处置分类从两类扩到四类**（ⓒ / ⓓ / 消除 / 语料缺口），四类相加恒等于本批处数）
   ⇒ **这条已提前达标**（973 ≫ 60，且数值面 46 + 前置纯函数面 93 + 文本体检面 57
   + 分段向量化面 **118** + 计算子进程面 **130** + **HTTP 路由面 92** 处 ≫ 原定的 ≥25 处）。
5. 文档 **7 份**同步（`README.md` + `docs/00`–`05`），`tblcheck` **7/7 OK**；
   `00-migration-plan.md` 的「明确不移植」清单里删掉 vector-qa 那一条，
   `01-module-mapping.md` 的 2 行 ⬜ 翻成 ✅。
6. `data/vector-qa/tasks/` 与 Node 同构，**历史任务可被 Java 直接接管**（含断点续跑）。
7. ✅ **V7/V8 已补齐**（`04-integration-guide.md`）：**6 个**新 Bean 覆盖点（原写「4 个」⇒ 据实修正：
   `vectorQaStore` / `vectorQaEmbeddingPort` / `vectorQaJobRegistry` / `vectorQaService` / `vectorQaRouter` /
   `vectorQaMaintenance`，加 V6 的 `vectorQaWorkerLauncher` 共 **7** 个 vector-qa 覆盖点；
   ⚠ **V8d 再加 `vectorQaOptionsFilter` ⇒ 现值 8 个 vector-qa 覆盖点、全工程 25 个**）、
   `vector-qa.*` 配置表**三行**（⚠ §11 原计划的 8 个键里**只落地 3 个**，其余 5 个的理由逐条写在 §11 的表里）、
   fork / in-process 两条退化、nginx 分组表新增「vector-qa 前缀整条切」一行、
   §8.1 的真 fork 冒烟五条命令（V6 已实测四种形态）+ **§8.2 新增的 vector-qa HTTP 冒烟清单**。
   ⚠ 第 6 条「历史任务可被 Java 直接接管」**未做真机验证**（需要一份 Node 写的真实 `data/vector-qa/tasks/`），
   但形状面已由 golden 逐字节钉住（A 段 89 例含 `task.json` 18 键固定序、`vectors.f32` 整份 sha256、
   `runs/run-<id>/<检查项>.jsonl` 与 7 天 TTL）⇒ 记为遗留里的**低风险项**。

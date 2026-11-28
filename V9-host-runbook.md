# V9 宿主机操作手册 — vector-qa 从 Node 切到 Java

> ⚠ **本文件是随 Phase 4 一起从迁移工作区（`/lqh/code/java/graph-builder-java`）合入本仓的**，
> 落点从仓外挪到了**仓根**，所以 `docs/` 里的引用前缀已由 `../../` 改成 `../`、`README` 里由 `../` 改成同级。
> ⚠ 下文引用的门禁数字（`mvn -B -o test` **183 类 / 2009 例**、`verify-goldens.sh` 一致 **23**、三份 golden 的 md5）
> 都是**迁移工作区**的口径：那边没有前端同源托管与内置模板库、却还带着后来被删掉的离线信封测试类，
> 而且**本仓没有 `parity/`**（golden 是冻结语料，`verify-goldens.sh` 跑不了）。
> **本仓合入 Phase 4 之后的实测门禁是 `mvn -B -o clean test` = 188 类 / 2010 例**
> （core **131** / **1353** + server **57** / **657**，**BUILD SUCCESS**、0 失败）；
> 其余步骤（起服务、HTTP 冒烟 ①–⑨、`§5` 关停面、nginx 灰度切换）**逐条照做即可**，与工作区无关。

> 交接时刻：2026-11-14 01:2x（Asia/Shanghai）。适用前提：Java 侧 Phase 4（`V0`–`V8h`）已全部交付、
> 四条门禁全绿（`mvn -B -o test` **183 类 / 2009 例**、`verify-goldens.sh` 一致 23 · 漂移 0 ·
> 生成器失败 0 · 跳过 4、`tblcheck` 7/7、三份 golden md5 未变）。
> ✅ **第一版跑到 §6 第①步撞出的那条真 bug**（`GET /api/vector-qa/env` 拿到 404
> `ORG_GRAPH_ROUTE_NOT_FOUND`）已由批次 **V8c** 修好（Spring 的两级 `@RequestMapping` 是**拼接**不是覆盖），
> **用户已在宿主机重打包复验通过**：第①步 **200**，404 壳 / 413 壳 / `tasks` 列表全部对上契约。
> ⚠ **同一轮复验又撞出第二条**（§6 第②步 `OPTIONS` 拿到 `200 + Allow` 而不是 `204 + 三条 CORS 头`；
> 带 `Origin` 的真预检是 `403`），已由批次 **V8d** 修好：新增 `VectorQaOptionsFilter`，在进
> `DispatcherServlet` **之前**把前缀下的 `OPTIONS` 交回 router（顺带关闭台账 **#277** / `docs/05` §12 **R10**）。
> ✅ **`V8d` 已由用户复验通过**（无 `Origin` 与带 `Origin` 的真预检都是 **204 + 三条头**、逐字对上），
> **§5 关停面两条也都过了**（§5.1 优雅关停：12 s 内父子全退、盘上 `cancelled`；§5.3 硬杀：worker ≤3 s 自退、
> 重启后收敛成 `interrupted`），**§6 冒烟 ①–⑨ 大部分对上契约**（含 `bge-m3` 真向量化跑到 `ready`）。
> ⚠ **同一轮又撞出第三、第四条**，已由批次 **V8e** 修好：
> ③ **CSV 下载的 `Content-Type` 少一个空格**（真机是 `text/csv;charset=utf-8`，契约要 `text/csv; charset=utf-8`）
> ——⚠ 真因**不是**「源码用了 `setContentType`」：源码本来就走 `setHeader`，而 **Tomcat 对 `Content-Type` 有特例**
> （先解析成 `contentInfo`、提交时再重新序列化），四条标准 Servlet API **全部归一化** ⇒ 新增 `ContentTypeWriter`
> 反射直写 `MimeHeaders`；④ **§5.1 关停时那行「`[vector-qa] 关停：已取消在跑/排队作业 N 个`」凭空消失**
> ——⚠ 真因**不是** logback 没 flush：`System.Logger` 两跳到 JUL，而 `LogManager$Cleaner` 在关停时刻
> `reset()` 掉所有 JUL handler ⇒ **桥被拆**，`VectorQaLogSink` 已改走 SLF4J（logger 名字面量不变）。
> ✅ **`V8e` 的三步已由用户在宿主机复验通过**（① `package` 成功 **183 类 / 2005 例**、jar **45 MB**；
> ② CSV 与 matrix 的 wire 头都是 `text/csv; charset=utf-8`（**带那个空格**），BOM 一次 / CRLF / RFC 5987 无损，
> JSON 壳与 `OPTIONS` 的 **204 + 三条头**不受影响；③ §5.1 那行关停日志**已落盘**，盘上 `cancelled` + `已取消`
> + 无 `pid` 键、子进程收干净）。
> ⚠ **同一轮又撞出第五条**，已由批次 **V8f** 修好：那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」
> 在真机 SIGTERM 下**同一毫秒打了两行**（线程名 `[tor-qa-shutdown]` 与 `[ionShutdownHook]`）——JVM shutdown hook
> 与 Spring 的 `destroyMethod` **两条关停路径都跑了取消 + 计数**，而 `cancelTaskWork` 对**活跃**运行只置
> `cancelled`、**不清** `runActive` ⇒ 两路都数到同一个作业。修法是 `cancelAllInFlight()` 在 `lock` 里
> **逐 job 认领**（`shutdownClaimed`）：认领到的才取消 / 才等 `exited` 闩 / 才计数，没认领到立刻返回 0
> ⇒ 那行日志**只打一次**，顺带把关停墙钟从「两轮 5 s + 5 s」压回**一轮**。
> ⇒ **§5.1 的判据从「出现一行」强化为「只出现一次（`grep -c` = 1）」**，§1 加检查表 **3e / 3f** 两步、§10 加对应诊断行。
> ⚠ **`V8g`（沙箱内自证撞出来的，宿主机**不需要新步骤**）**：跑 `V8f` 收尾门禁时
> `-Dtest=VectorQaMaintenanceTest` 出现过**一次间歇性失败**（11 例挂 1 例：
> `stopCancelsQueuedRunsAtOnceAndNeverLaunchesThem` 报 `expected: "cancelled" but was: "queued"`、
> 整例 **10.04 s**）。单跑那 1 例绿、整类连跑 10 次全绿（≈1/11）、源码与 `V8f` 收尾**逐字节相同**
> ⇒ 判定为**一直存在的竞态**并已修：`V8f` 把「认领」放进 `lock`、「逐个取消」留在**锁外**，
> 于是取消**活跃**那条会让 waiter 清掉 `runActive` ⇒ `pumpRuns()` 把**排队**那条提起来
> **真启动一个子进程**，而第二轮 `cancelTaskWork` 恰好在 `job.child` 还没赋值那一刻看到它
> ⇒ **只置 `cancelled`、一发 `terminate()` 都发不出去**。修法是**认领 + 取消并进同一次持锁**
> （`VectorQaJobRegistry` **1265 → 1280**），回归钉 **11 → 12 例**。
> ⇒ **§5.1 因此多一条判据**：起**两条**运行（一活跃一排队）再 SIGTERM 时，**排队那条也必须当场
> `cancelled`**（不是停在 `queued`），且 `pgrep -af VectorQaWorkerMain` **全程只应看到一个**子进程；
> §1 的 **3e** 步期望值随之从 `Tests run: 11` 变 **12**、§10 加对应诊断行。
> ⚠ 这一面**沙箱内已确定性钉住**（靠 `RecordingLauncher.signalDelayMillis` = 400 ms 把微秒级窗口
> 放大成必然命中）⇒ **复验 `V8f` 那行日志时顺带就覆盖了**，不必专门为它加宿主机步骤。
> ⚠ **`V8h`（用户复验 `V8f`/`V8g` 时撞出来的第六条，宿主机**不需要新步骤**）**：那一轮**行为面全对**
> （作业真 `running` 时 SIGTERM ⇒ 父进程 12 s 内退、盘上 `cancelled` + `已取消` + 无 `pid` 键、零孤儿、
> 重启 reconcile 正常），但那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」在 stdout 里
> `grep -c` = **0**、**整个关停阶段无任何日志输出**（`V8e` 那轮是**两行**、`V8f`–`V8g` 变 **0** 行）。
> 用户猜的两条（「日志路径没走到」/「logback 没 flush」）**都被实证否证**：沙箱里真 JVM + 真 `SIGTERM`
> 探针的 trace 显示 `logSink.info` **确实被调用了**、`cancelled == 1`，而那行**没落到 stdout**。
> 真因是**发生顺序**：`logging.register-shutdown-hook` **缺省 `true`** ⇒ `LogbackLoggingSystem` 的
> `LoggerContext.stop()` 挂在 Spring `SpringApplicationShutdownHook` 的**第 ③ 步**，而 `destroyMethod = "stop"`
> 跑在**第 ① 步**（`closeAndWait` 同步关上下文）**里面** ⇒ `V8f` 的逐 job 认领让 hook 那一路
> **几乎总是先抢到**作业、`stop()` 数到 **0** **毫秒级返回**（探针实测 **0.023 s**）⇒ 上下文立刻关完、
> logback 在 **t+ε** 被停 ⇒ hook 那一路 **t+5 s** 写的那行**落进死 appender**。
> 修法是给 `VectorQaMaintenance` 加「**关停轮次闩**」（`roundLock` + `roundLatch` + `enterRound()` /
> `exitRound()` + 上界 `ROUND_JOIN_MILLIS ≈ 11 s`）：**后到那一路必须 join 先到那一路的完整一轮
> （含日志语句本身）才返回** ⇒ `stop()` 把 `context.close()` 挡住 ⇒ logback 还活着 ⇒ 那行**必然落盘、
> 且只有一行**；join 之后**仍跑自己那一遍**（不重开 `V8f` 拒绝掉的「一次性闸门」那个洞）。
> ⇒ **§5.1 的判据仍是「`grep -c` = 1」**（`V8f` 之前 **2**、`V8f`–`V8g` **0**），
> §1 的 **3e** 步期望值随之从 `Tests run: 12` 变 **13**、并新增 **3g** 步（jar 面自证「关停轮次闩」在包里），
> §10 加「**0 行**」那一行诊断。⚠ 关停墙钟可能比 `V8g` 那版**多几秒**（`stop()` 现在会**阻塞**到本轮
> 关停做完，把「取消」与「关上下文」串行化了），但**不会翻倍**（沙箱探针实测 `5.0217 s` →
> `5.0231–5.0244 s`）⇒ `TimeoutStopSec` 仍建议 **60**、§5.1 的 `sleep` 放宽到 **15**。
> ⇒ **需要再 `mvn -B -o -DskipTests package` 出一次 fat jar**，然后照本手册跑；
> §1 的检查表 **3c / 3d / 3e / 3f** 步、§5.1 的判据（**只出现一次**）、§6 第②⑦⑧步与 §10 已补上对应的自证与诊断行。
> 本手册是**执行序**，不是契约文档：每一步都写清「跑什么、期望看到什么、不对怎么办」。
> 契约与推导在 `graph-builder-java/docs/`（`02-api-contract.md` §7、`04-integration-guide.md` §8、
> `05-vector-qa-migration-plan.md` §5 的 **D1** 表（「父死子亡」那一行）/ §10.2）。
> ⚠ 本文与 `HANDOFF-graph-builder-java.md` 一样**刻意放在工作区根目录**、不在 `docs/` 里 ⇒
> 不参与 `tblcheck`、不影响「7 份文档」计数。

---

## 0. 前置条件（开工前逐条打勾）

- [ ] 宿主机有 **JDK 17** 与 **Maven**，`/root/.m2`（或对应仓库）里依赖齐 ⇒ `mvn -B -o` 能离线跑通。
- [ ] Node 版仍在跑，`/api/vector-qa/**` 目前指向 Node（**切换前不要停 Node**）。
- [ ] 知道数据根目录（Node 侧的 `DATA_DIR`，例：`/srv/graph-builder/data`）⇒
      vector-qa 的任务目录是 `<DATA_DIR>/vector-qa/tasks`。
- [ ] **备份任务目录**：`cp -a <DATA_DIR>/vector-qa /srv/backup/vector-qa-$(date +%F)`
      （切换本身不改数据，但 `prune` 会删过期任务，留一份好回滚）。
- [ ] 有 nginx 配置的写权限与 `nginx -s reload` 权限。
- [ ] 有一个能用的 embedding Key（`/env` 要能返回 `enabled:true`，否则 ⑤ 向量化会 400）。
- [ ] 有一个空闲端口给 Java（例：**3100**；灰度期 Node 继续占 3000）。
- [ ] ⚠ **不可与 Node 双跑**：两侧的 `prune` 会互删对方的过期任务目录（`docs/04` §6.2）。
      切换是「一条前缀一次性从 Node 挪到 Java」，不是「两边同时接流量」。

---

## 1. 构建与自证（≈3 min）

```bash
cd graph-builder-java
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64

mvn -B -o test | tail -12
#   期望 BUILD SUCCESS；core 133 类 / 1399 例 + server 50 类 / 610 例 = 183 类 / 2009 例，
#        failures=0 errors=0 skipped=0（NodeParityTest 若找不到 /lqh/code/graph-builder/data 会整类自跳过）

bash parity/verify-goldens.sh | tail -3
#   期望「一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4」

mvn -B -o -DskipTests package
JAR=graph-builder-server/target/graph-builder-server-1.0.0.jar
ls -lh $JAR          # 期望 45M（V8h 那一版实测 46260917 字节、V8g 那版 46260286、V8f 那版 46260269、V8e 那版 46259794 ≈ 44.1 MiB；⚠ 字节数每批会小幅浮动，
                     #   别把它当硬判据（每批重打包都会变一点），认 45M 这个量级 + 下面的 3b/3c/3d/3e/3f 五条），主类 com.graphbuilder.server.GraphBuilderApplication
#   ⚠ `ls -lh` 向上取整 ⇒ 显示 45M；早先文档里写的「≈44 MB」是**同一个 jar 的另一种口径**，不是体积变了

# ⚠⚠ V8c 之后必做：往 jar 里直接验两级注解（**不用起服务**就能确认这个包带着修复）
unzip -p $JAR BOOT-INF/classes/com/graphbuilder/server/web/VectorQaController.class > /tmp/VQController.class
javap -v /tmp/VQController.class | grep -A3 'RequestMapping('
#   期望**正好两处**：类级 value=["/api/vector-qa"]、方法级 value=["","/**"]
#   ⇒ Spring 拼出来是 /api/vector-qa 与 /api/vector-qa/**（**单前缀**）。
#   若方法级里又出现 "/api/vector-qa" 字样 ⇒ 打的是**修复前**的包，别往下走（先 mvn clean 再打）

# ⚠⚠ V8d 之后再加一条（检查表第 3c 步）：确认 OPTIONS 的 Filter 真进了包（**不用起服务**）
unzip -l $JAR | grep VectorQaOptionsFilter.class
#   期望看到 BOOT-INF/classes/com/graphbuilder/server/web/VectorQaOptionsFilter.class
#   ⇒ 没有这一行 = 打的是 V8d 之前的包，§6 第②步会退回「200 + Allow」（见 §10 对应行）

# ⚠⚠ V8e 之后再加一条（检查表第 3d 步）：确认 wire 面的 ContentTypeWriter 真进了包（**不用起服务**）
unzip -l $JAR | grep -E 'ContentTypeWriter\.class|VectorQaLogSink\.class'
#   期望**两行**：BOOT-INF/classes/com/graphbuilder/server/web/ContentTypeWriter.class
#              + BOOT-INF/classes/com/graphbuilder/server/service/VectorQaLogSink.class
#   ⇒ 少了 ContentTypeWriter = 打的是 V8e 之前的包，§6 第⑦⑧步的 Content-Type 会**少一个空格**（见 §10）

# ⚠⚠ V8e 的两条回归钉（都**不绑端口**，沙箱里也跑得动，≈40 s）
mvn -B -o -pl graph-builder-server -am test \
    -Dtest=ContentTypeWriterTest,VectorQaLogSinkTest -Dsurefire.failIfNoSpecifiedTests=false | tail -4
#   期望 Tests run: 13, Failures: 0（wire 面 9 例 + 关停日志面 4 例）
#   ⚠ `-pl graph-builder-server` **必须带 `-am`**，否则离线解析不到 core、直接失败

# ⚠⚠ V8f 之后再加一条（检查表第 3e 步）：关停面「只取消一次」+ V8g「取消不许触发 pumpRuns」
#      + V8h「关停日志必须赶在 logging teardown 之前写完」的回归钉（**不绑端口**，≈11 s）
mvn -B -o -pl graph-builder-server -am test \
    -Dtest=VectorQaMaintenanceTest -Dsurefire.failIfNoSpecifiedTests=false | tail -4
#   期望 Tests run: 13, Failures: 0（V8f 之前是 9 例；V8f 加两颗「hook 与 destroyMethod 同毫秒竞速 ⇒ 只取消一次」，
#        V8g 再加一颗「取消活跃那条不许把排队那条 pump 起来」= cancellingTheActiveRunMustNotPumpTheQueuedOne，
#        V8h 再加一颗「后到那条关停路径返回时那行日志必须已经写完」
#              = theLatePathMustNotReturnBeforeTheShutdownLogLineIsWritten）
#   ⚠ 整类要 ≈10–11 s：那两颗各要吃满一轮 kill-wait 5 s（+5 s）——**不是卡住**，别 Ctrl-C
grep -c shutdownClaimed graph-builder-server/src/main/java/com/graphbuilder/server/service/VectorQaJobRegistry.java
#   期望 8（2 个字段 + 4 处认领 + 2 处回滚）⇒ = 0 说明手里这份源码是 V8f 之前的，打出来的包 §5.1 会打两行
#   ⚠ V8g 只挪了锁边界、没动这个标志 ⇒ 计数仍是 8；要认 V8g 那一版就看 wc -l 应为 **1280**（V8f 那版 1265）

# ⚠⚠ V8f 的 jar 面自证（检查表第 3f 步，**不用起服务**）：认领标志真进了包
VQREG=BOOT-INF/classes/com/graphbuilder/server/service/VectorQaJobRegistry
unzip -p $JAR "$VQREG\$RunJob.class"   > /tmp/VQRunJob.class
unzip -p $JAR "$VQREG\$EmbedJob.class" > /tmp/VQEmbedJob.class
javap -p /tmp/VQRunJob.class   | grep -c shutdownClaimed     # 期望 1
javap -p /tmp/VQEmbedJob.class | grep -c shutdownClaimed     # 期望 1
#   ⇒ 任一个是 0 = 打的是 V8f 之前的包，§5.1 那行日志会打**两行**（见 §10）
#   ⚠ 内部类的 $ 在双引号里要写成 \$，否则被 shell 当变量展开成空

# ⚠⚠ V8h 之后再加一条（检查表第 3g 步，**不用起服务**）：「关停轮次闩」真进了包
unzip -p $JAR BOOT-INF/classes/com/graphbuilder/server/service/VectorQaMaintenance.class > /tmp/VQMaint.class
javap -p /tmp/VQMaint.class | grep -c roundLatch                    # 期望 **1**（那个字段）
javap -p /tmp/VQMaint.class | grep -cE 'enterRound|exitRound'       # 期望 **2**（两个私有方法）
#   ⇒ 任一个是 0 = 打的是 V8h 之前的包，§5.1 那行日志会**一行都不出现**（grep -c = 0，见 §10）
#   ⚠ 想认到字节级：这个 class 的 md5 应是 2896e1a672680c8f483adad7e773c450（V8h 那一版）
wc -l graph-builder-server/src/main/java/com/graphbuilder/server/service/VectorQaMaintenance.java
#   期望 **296**（V8f/V8g 那版 188；VectorQaLogSink 应是 **99**，V8e 那版 84）
```

不对就别往下走：先 `git`/备份对比，或直接把 `mvn` 输出的第一条 `FAILURE` 贴回来。

---

## 2. 配置（vector-qa 只有 3 个键）

| 键 | env | 缺省 | 说明 |
| --- | --- | --- | --- |
| `graph-builder.vector-qa.data-dir` | `VECTOR_QA_DATA_DIR` | 空 ⇒ `<DATA_DIR>/vector-qa/tasks` | **留空即与 Node 共用同一份数据目录**（推荐，切换不需要迁数据） |
| `graph-builder.vector-qa.worker.jvm-args` | `VECTOR_QA_WORKER_JVM_ARGS` | `-Xshare:auto -XX:TieredStopAtLevel=1` | 计算子进程的 JVM 参数。⚠ 覆盖是**整串替换**；缺省串里**没有 `-Xmx`**，要限堆自己写全 |
| `graph-builder.vector-qa.worker.kill-wait-millis` | `VECTOR_QA_KILL_WAIT_MILLIS` | `5000` | 取消 = SIGTERM → 等这么久 → SIGKILL（也是关停 hook 的等待量） |

另外两件与 vector-qa 直接相关的宿主配置：

- **embedding Key**：按 `docs/04-integration-guide.md` §7 的对照表配 `graph-builder.llm.provider-keys.*`
  （或对应 env）。⚠ 计算子进程的环境**只透传 `PATH` / `JAVA_HOME` / `LANG`**，
  八个模型 Key 一个都进不去 ⇒「计算过程不调模型」是结构性保证，别试图给子进程加 Key。
- **请求体上限**：20 MB 的判定在 Java 侧的 `VectorQaRouteContext.body()` 里，
  网关的 `client_max_body_size` 必须 **> 20m**，否则拿到的是网关自己的 413 壳（见 §7）。

---

## 3. 起服务（形态 A：独立进程）

### 3.1 前台试跑（先确认能起）

```bash
cd graph-builder-java
DATA_DIR=/srv/graph-builder/data PORT=3100 \
  java -jar graph-builder-server/target/graph-builder-server-1.0.0.jar
```

期望启动日志里能看到（顺序不重要）：

- Spring 上下文完整初始化（沙箱里验到的是 **1419 ms**，宿主机更快）；
- `[vector-qa]` 开头的行在**干净启动时是 0 行**（这是对的，别当异常查）：`StartupReconciler` 只是把上次没跑完的 run
  在**盘上**从 `running` / `queued` 收敛成 `interrupted`（文案「质检过程中服务重启了，请重新发起」是**写进 run 记录**、
  **不打日志**，见 `VectorQaJobRegistry.java:493`）；`prune()` 那行「已清理过期任务 N 个：…」**只有真删了才打**；启动自检那行的前缀是 `[graph-builder]`（2026-11-14 沙箱实测：`[vector-qa]` 计数 = 0）

健康探针：

```bash
curl -s http://127.0.0.1:3100/healthz | python3 -m json.tool
#   期望 {"ok":true,"service":"graph-builder","time":"…"} —— **公网模式就这三键**；只有 `MODEL_MODE=offline` 才多一个 "models":{…}（键序 `models` 恒在最后，见 HealthController 类注释）
curl -s http://127.0.0.1:3100/api/vector-qa/env | python3 -m json.tool
#   期望 {"success":true,"data":{"enabled":true,"provider":"…","model":"…","dim":…}}
#   ⚠ enabled:false ⇒ 先回去配 embedding Key，别继续
```

### 3.2 systemd（推荐；关停面依赖 SIGTERM）

`/etc/systemd/system/graph-builder-java.service`：

```ini
[Unit]
Description=graph-builder (Java) — org-graph + vector-qa
After=network.target

[Service]
Type=simple
User=graph-builder
WorkingDirectory=/srv/graph-builder/graph-builder-java
Environment=JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
Environment=DATA_DIR=/srv/graph-builder/data
Environment=PORT=3100
ExecStart=/usr/lib/jvm/java-17-openjdk-amd64/bin/java -jar \
  /srv/graph-builder/graph-builder-java/graph-builder-server/target/graph-builder-server-1.0.0.jar
KillSignal=SIGTERM
TimeoutStopSec=60
Restart=on-failure

[Install]
WantedBy=multi-user.target
```

⚠ **`TimeoutStopSec` 别小于 30 s**：批次 V8b 的关停面是「SIGTERM 计算子进程 → 等
`kill-wait-millis`（5 s）→ SIGKILL → 再等 5 s」，一个在跑的作业最多占 **≈10 s**，
加上 Spring 关上下文与 Tomcat 排空，60 s 是安全值。设太短会让 systemd 直接 SIGKILL 父进程，
于是退化成 §5.3 那条路径（子进程自己轮询父 PID 后 `halt(2)`，盘上停在 `running`）。

```bash
systemctl daemon-reload && systemctl enable --now graph-builder-java
journalctl -u graph-builder-java -f      # 看启动自检那几行
```

---

## 4. 计算子进程冒烟（不走 HTTP，≈2 min）

照 `docs/04-integration-guide.md` **§8.1** 的 ①–④ 跑（这四条已在开发机实测通过，
宿主机只是复核）：① 无参的用法守卫（退出码 1 + stdout 一行 JSON）、② 清空环境跑完整一次
（退出码 0 + `{type:done}` + 盘上 **11 张** `.jsonl` + `status:done` + **没有 `pid` 键**）、
③ exploded classes 形态、④ SIGTERM ⇒ 退出码 **143**。

```bash
JAR=graph-builder-server/target/graph-builder-server-1.0.0.jar
MAIN=com.graphbuilder.core.vectorqa.VectorQaWorkerMain
PL=org.springframework.boot.loader.launch.PropertiesLauncher
TASK=<DATA_DIR>/vector-qa/tasks/vq-<任务ID>       # 一个已向量化完成的任务
RUN=$(ls $TASK/runs | sed 's/^run-//;s/\.json$//' | head -1)

env -i PATH=/usr/bin:/bin JAVA_HOME=$JAVA_HOME LANG=C.UTF-8 \
  $JAVA_HOME/bin/java -Xshare:auto -XX:TieredStopAtLevel=1 -cp $JAR \
  -Dloader.main=$MAIN $PL $TASK $RUN ; echo "exit=$?"
```

⚠ **重跑同一个 `runId` 前先把运行记录改回 `queued`**，否则 `status` 已是 `done`、
键序与 `pid` 的位置都不同，看起来像漂移。

---

## 5. 关停面验证（批次 V8b 新增：「父死子亡」的两半）

这是**本轮新代码**，必须在宿主机验一次（沙箱禁绑端口，起不了真服务）。
三条分别验：① 优雅关停收干净子进程 + 盘上落 `cancelled`；② hook 真的挂上了 JVM；
③ 父进程被 SIGKILL 时子进程自己退（另一半保险）。

### 5.1 优雅关停（SIGTERM 父进程）

```bash
BASE=http://127.0.0.1:3100/api/vector-qa
VQ=<DATA_DIR>/vector-qa/tasks
TASK=<一个已 ready 的任务ID>

# 起一次质检，等它真跑起来（盘上 status:"running" 且有 pid 键）
RUN=$(curl -s -X POST "$BASE/tasks/$TASK/runs" -H 'Content-Type: application/json' -d '{}' \
  | python3 -c 'import sys,json;print(json.load(sys.stdin)["data"]["runId"])')
sleep 2
python3 -c "import json;d=json.load(open('$VQ/$TASK/runs/run-$RUN.json'));print(d['status'], d.get('pid'))"
#   期望 running <一个数字 PID>
pgrep -af VectorQaWorkerMain                 # 期望看得到一个子 JVM

# 给**父进程**发 SIGTERM（= systemctl stop）
kill -TERM $(pgrep -f 'graph-builder-server-1.0.0.jar' | head -1)
sleep 15      # ⚠ 别写 8：关停面最多 ≈10 s（SIGTERM → 等 kill-wait-millis 5 s → SIGKILL → 再等 5 s）
              # ⚠ V8h 起放宽到 15：stop() 现在会**阻塞**到本轮关停（含 join，上界 ≈11 s）做完，
              #   好让那行日志赶在 logback 被停之前写完；墙钟只多几秒、**不会翻倍**
pgrep -af VectorQaWorkerMain ; echo "child-left=$?"    # 期望无输出（child-left=1）
python3 -c "import json;d=json.load(open('$VQ/$TASK/runs/run-$RUN.json'));\
print(d['status'], repr(d.get('error')), 'pid' in d)"
#   期望 cancelled '已取消' False
#   ⚠ 若这里还是 running：说明子进程没被收 ⇒ 看父进程日志里有没有
#     「[vector-qa] 关停：已取消在跑/排队作业 N 个」那一行，没有就是 hook/destroyMethod 没跑到
#   ⚠⚠ 反过来：**盘上已 cancelled、子进程也消失了，但日志里没有那一行** ⇒ 不是 hook 没跑，
#     是批次 V8e 修的那条「关停时刻日志门面已死」（VectorQaLogSink 被换回 System.Logger）⇒ 见下面那段
```

期望父进程日志（journalctl 或 stdout）里**只出现一次**（⚠ 前面会带 logback 的时间戳 / 线程名 / 级别 /
logger 名，认**消息正文**这一段即可；logger 名是 `com.graphbuilder.server.vectorqa`，
Boot 缺省 pattern 会把它缩写成 `c.g.s.vectorqa`，线程名应是 `vector-qa-shutdown` 或 `SpringApplicationShutdownHook`）：

```
[vector-qa] 关停：已取消在跑/排队作业 1 个
```

判据用 `grep -c` 钉死（**只出现一次**，不是「至少一次」）：

```bash
grep -c '\[vector-qa\] 关停：已取消在跑/排队作业' <父进程日志文件>        # 期望 **1**
#   ⚠ 批次 V8f 之前真机上是 **2**：同一毫秒、两行、线程名分别是 [tor-qa-shutdown] 与 [ionShutdownHook]
#     ——JVM shutdown hook 与 Spring destroyMethod 两条关停路径**并发**、都数到同一个作业。
#     取消本身幂等（盘上照样 cancelled、子进程照样收干净），但**关停墙钟会翻倍**（两轮 5 s + 5 s ≈ 20 s，
#     可能撞上 systemd 的 TimeoutStopSec）⇒ 诊断见 §10 对应那一行
#   ⚠ 批次 V8f–V8g 真机上是 **0**（行为面全对、整个关停阶段**无任何日志**）：hook 那一路先抢到作业、
#     stop() 数到 0 毫秒级返回 ⇒ context.close() 立刻走完 ⇒ Spring 在第 ③ 步把 logback 停掉，
#     而 hook 那一路 t+5 s 才写那行 ⇒ **落进死 appender**。V8h 用「关停轮次闩」挡住 ⇒ 诊断见 §10 对应那一行
#   ⚠ 判据就是**恰好一行**：0 行与 2 行都是缺陷（0 行 = 顺序问题、2 行 = 认领问题）
```

⚠ **`V8g` 之后再加一条判据（要专门验就起两条运行）**：若关停时队列里**还排着**一条
（一条活跃 + 一条排队），那**排队那条也必须当场落 `cancelled`**（不是停在 `queued`），
且关停期间 `pgrep -af VectorQaWorkerMain` **全程只应看到一个**子进程（不许冒出第二个）。
⚠ `V8g` 之前的行为是：取消活跃那条 ⇒ waiter 清掉 `runActive` ⇒ `pumpRuns()` 把排队那条
**白起一个子进程**，而盘上停在 `queued`（要等下次重启由 `StartupReconciler` 收敛成 `interrupted`）
⇒ 诊断见 §10 对应那一行。⚠ 只起**一条**运行的常规复验**照不到**这一面（它本来就只有一条）。

沙箱里也能自查这一条（**不绑端口**，≈11 s）：

```bash
mvn -B -o -pl graph-builder-server -am test -Dtest=VectorQaMaintenanceTest | tail -4
#   期望 Tests run: 13, Failures: 0（含两颗「同毫秒竞速 ⇒ 只取消一次」+ 一颗「取消不许 pump 起排队那条」
#        + 一颗「后到那条关停路径返回时那行日志必须已经写完」的钉）
grep -c shutdownClaimed graph-builder-server/src/main/java/com/graphbuilder/server/service/VectorQaJobRegistry.java
#   期望 **8** ⇒ = 0 说明跑的是 V8f 之前的 jar / 认领标志被去掉了
#   跑的是**已打好的 jar** 时改用 §1 的 3f 步（javap 认 RunJob / EmbedJob 两个内部类里的字段）
```

⚠⚠ **行为全对、这一行却缺失（`grep -c` = 0）⇒ 有两个可能的病因，按顺序排**：
**病因 A（批次 `V8h`，台账 **#288**）——写的时候接收方已经死了**：`logging.register-shutdown-hook`
缺省 `true` ⇒ `LoggerContext.stop()` 挂在 Spring `SpringApplicationShutdownHook` 的**第 ③ 步**，
而 `destroyMethod = "stop"` 跑在**第 ① 步**（`closeAndWait`）里面 ⇒ 若 `VectorQaMaintenance` 的
「**关停轮次闩**」不在了（宿主覆盖了 `vectorQaMaintenance` Bean、或跑的是 V8h 之前的 jar），
`stop()` 认领不到就毫秒级返回、上下文立刻关完、logback 在 t+ε 被停，而 hook 那一路 t+5 s 才写 ⇒ 落进死 appender。
自查：§1 的 **3g** 步（`javap -p … | grep -c roundLatch` 应为 **1**、`grep -cE 'enterRound|exitRound'` 应为 **2**），
源码 `wc -l VectorQaMaintenance.java` 应为 **296**。
**病因 B（批次 `V8e`，台账 **#282**）——桥被拆**：
`VectorQaLogSink.SYSTEM` 若被换回 `System.Logger`，JDK 会走 `System.Logger → JUL → SLF4JBridgeHandler`
**两跳**，而 `LogManager` **自己**注册的关停钩子（`LogManager$Cleaner`）在 JVM 关停时**先** `reset()` 掉
所有 JUL handler ⇒ **桥被拆、一个字都不落**。自查两条：

```bash
grep -n 'System\.getLogger\|LoggerFactory' \
  graph-builder-server/src/main/java/com/graphbuilder/server/service/VectorQaLogSink.java
#   期望只看到 org.slf4j.LoggerFactory（出现 System.getLogger 就是改回去了）
mvn -B -o -pl graph-builder-server -am test -Dtest=VectorQaLogSinkTest | tail -4
#   期望 Tests run: 4, Failures: 0（根因那颗会先摘掉 JUL 根 handler 复现关停时刻）
```

⚠ **病因 B 别去调 `logging.register-shutdown-hook`、也别怀疑 logback 没 flush**：探针实测（5 次复现全一致）
运行期 JUL 根 handler 是 `1[SLF4JBridgeHandler]`、**关停时刻变成 `0[]`**，同一时刻**直接走 SLF4J 的那条每次都落盘**，
该开关两种取值下结论**相同**。
⚠ **病因 A 也别用「关掉 `logging.register-shutdown-hook`」去修**：那只是把症状掩盖（宿主自己的配置未必跟着改），
正解是保住**顺序**（后到那一路 join 先到那一路的完整一轮）；同理也**别**把关停日志改成 `System.out.println`
——它能绕过 logback，但会丢掉时间戳 / 级别 / logger 名与宿主的 appender 路由。
⚠ 若宿主**覆盖** `vectorQaMaintenance` 这个 Bean（把清理交给平台定时任务），join 语义随之消失
⇒ 「关停日志在 logging 系统 teardown 之前写完」得由平台自己保证（`docs/04` §5.6 第五条陷阱）。

### 5.2 hook 真的挂上了 JVM（可选，但很便宜）

```bash
# 服务在跑时抓一份线程转储，应当能看到 hook 线程名
jstack $(pgrep -f 'graph-builder-server-1.0.0.jar' | head -1) | grep -c 'vector-qa-shutdown'
#   ⚠ 期望 **0**：hook 只在 JVM 退出时才被启动，平时不在线程表里。
#   真正要验的是「关停时它跑了」——即 §5.1 里那一行日志 + 子进程消失。
#   想看线程名，用 kill -TERM 之后立刻 jstack（窗口很短），或直接看日志。
```

单测层面这件事已经钉住：`VectorQaMaintenanceTest`（11 例）+ `ServerConfigurationWiringTest`
的 `initMethod` 断言（`shutdownHook()` 非空 + 线程名 `vector-qa-shutdown`）。

### 5.3 父进程被 SIGKILL（另一半保险：worker 轮询父 PID）

```bash
# 再起一次质检，等它跑起来
RUN=$(curl -s -X POST "$BASE/tasks/$TASK/runs" -H 'Content-Type: application/json' -d '{}' \
  | python3 -c 'import sys,json;print(json.load(sys.stdin)["data"]["runId"])')
sleep 2
CHILD=$(pgrep -f VectorQaWorkerMain | head -1)
kill -9 $(pgrep -f 'graph-builder-server-1.0.0.jar' | head -1)     # 父进程被硬杀，hook 不会跑
sleep 3
ps -p $CHILD > /dev/null; echo "child-alive=$?"                     # 期望 child-alive=1（已自己退）
python3 -c "import json;d=json.load(open('$VQ/$TASK/runs/run-$RUN.json'));print(d['status'], 'pid' in d)"
#   期望 running True —— ⚠ **这是刻意的**：worker 不装 shutdown hook 补终态（Node 同口径），
#   终态由父进程的 finalizeRun 补；父进程被硬杀就没人补，留给下次启动的 reconcile
systemctl start graph-builder-java        # 或重新前台起
sleep 3
python3 -c "import json;d=json.load(open('$VQ/$TASK/runs/run-$RUN.json'));print(d['status'], d.get('error'))"
#   期望 interrupted 质检过程中服务重启了，请重新发起
```

worker 侧的判据是 **PID + 启动瞬间**（防 PID 复用），轮询间隔 **1 s** ⇒ 子进程最多再活 ≈1–2 s。
它退出的码是 **2**（父进程消失），与 0（成功）/ 1（异常）并列。

---

## 6. HTTP 冒烟（19 个端点里的 14 个，≈10 min）

照 `docs/04-integration-guide.md` **§8.2** 的 ①–⑨ 逐条跑，`BASE` 换成 Java 的端口：

```bash
BASE=http://127.0.0.1:3100/api/vector-qa
```

| 步 | 打什么 | 期望 |
| --- | --- | --- |
| ① | `GET /env` | 200 + `{success:true,data:{enabled,…}}`。⚠ **这一步同时自证「Spring 的注册路径对不对」**：若拿到 **404 `ORG_GRAPH_ROUTE_NOT_FOUND`** + 服务端日志 `No mapping for GET /api/vector-qa/env` ⇒ 是两级 `@RequestMapping` **拼接**错了（批次 **V8c** 已修成 `{"", "/**"}`，回归钉 `VectorQaControllerMappingTest`）⇒ **别往下走、也别切 nginx**：19 个端点会全部 404。先确认跑的是**当前源码**新打的 fat jar |
| ② | `OPTIONS /tasks`；`GET /nope`；`GET /tasks/<不存在的ID>`；`POST /tasks` 灌 >20MB | 204 + **三条 CORS 头**（`Access-Control-Allow-Origin: *`、`Access-Control-Allow-Methods: GET, POST, PUT, DELETE, OPTIONS`、`Access-Control-Allow-Headers: Content-Type`），**且没有 `Allow` / `Accept-Patch` / `Content-Type`**；404 `VECTOR_QA_NOT_FOUND`「接口不存在」；404 同前；413 `REQUEST_TOO_LARGE`「请求体超过 20 MB」。⚠ `OPTIONS` 若拿到 **200 + `Allow: GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS`** ⇒ Spring 的 `HttpOptionsHandler` 抢答了、`vectorQaOptionsFilter` 没生效（批次 **V8d**，回归钉 `VectorQaOptionsFilterTest`）⇒ 见 §10 对应行，**先别切 nginx** |
| ③ | `POST /tasks`（`.xlsx` 的 base64） | 200 + `data.taskId`，`$VQ/$TASK/source.xlsx` 已落盘 |
| ④ | `PUT /tasks/:id/config`（先 `dryRun:true` 再真写） | dryRun 响应**五个键、这个序**：`dryRun/config/validation/preview/intent` |
| ⑤ | `POST /tasks/:id/embed` → 轮询 `GET /tasks/:id` | `{task:{…status:"embedding"},position:0}`；详情末尾**追加 `activity`**（三面）；跑到 `ready` |
| ⑥ | `POST /tasks/:id/runs` → `GET …/runs/:runId` | RunDetail = 运行文件全部键 + **末尾 `progress`、`position` 两键** |
| ⑦ | `GET …/runs/:runId/items?check=byId&page=1&pageSize=20`；`GET …/export?check=byId` | 分页壳六键；CSV 带 `Content-Disposition` 的 **RFC 5987** 那段、**BOM 只一次**、行尾恒 CRLF；⚠ **`Content-Type` 必须是 `text/csv; charset=utf-8`——分号后那一个空格不能少**（批次 **V8e**，判据见下面那段 `curl`） |
| ⑧ | `GET /tasks/:id/matrix` | 流式下载带 `Content-Length`（实测 **1263**）；`Content-Type` 同样是 **`text/csv; charset=utf-8`（带那个空格）**；没跑过带矩阵的质检时是 null 面 |
| ⑨ | `GET /tasks`；`POST /tasks/:id/clone`；`DELETE /tasks/:id` | 列表 `createdAt` 倒序（**调用即触发一次惰性过期清理**）；克隆出新 taskId；删除返回 `{taskId,deleted:true}` |

⚠ 两条 `Content-Type` **刻意不同**，别统一改：JSON 是 `application/json;charset=utf-8`
（分号后**无**空格），CSV 下载是 `text/csv; charset=utf-8`（**有**空格）。
⚠⚠ **那一个空格是批次 `V8e` 才保住的**（台账 **#281**）：Tomcat 对 `Content-Type` 有**特例**——
不把它当普通头存，而是先解析成 `contentInfo`、提交时再**重新序列化** ⇒ `setContentType` / `setHeader` /
`addHeader` / 小写 `content-type` **四条标准 API 全部归一化**，纯 Servlet API 表达不出带空格的字面量。
现在由 `ContentTypeWriter` 反射直写 `MimeHeaders`（**先 `setContentType(null)` 清掉 `contentInfo`、
再 `setValue("Content-Type").setString(字面量)`**）。真机自查：

```bash
curl -sD- -o /dev/null "$BASE/tasks/$TASK/runs/$RUN/details/checks/export?check=byId" | grep -i '^content-type:'
#   期望逐字：Content-Type: text/csv; charset=utf-8      ← 分号后**有且只有一个**空格
curl -sD- -o /dev/null "$BASE/tasks/$TASK/matrix" | grep -i '^content-type:'
#   期望同上（SSE 那条同理：/api/graph-builder/sessions/:id/audit-stream 应是 text/event-stream; charset=utf-8）
```

⚠ 若**少了那个空格** ⇒ `ContentTypeWriter` 的反射**静默降级**了（见 §10 对应行）：查容器是不是 Tomcat、
`ResponseFacade#response` 字段名有没有变；⚠ **charset 那半段始终是保住的**，少的只是 RFC 9110 OWS 规则下
**语义无关**的空格（浏览器与 `curl` 都不报错）⇒ 只有**逐字对拍**才会红。

✅ **② 那发 `OPTIONS` 已由批次 `V8d` 接管**（台账 **#277** / `docs/05` §12 **R10** **已结案**）：
`VectorQaOptionsFilter` 在进 `DispatcherServlet` **之前**把前缀下的 `OPTIONS` 交回**同一个** `VectorQaRouter`
⇒ **带不带 `Origin` 都是 204 + 那三条头**；Spring 的 `HttpOptionsHandler`（`200 + Allow + Accept-Patch`）
与 `PreFlightHandler` + 第 0 位 CORS 拦截器（`403 Invalid CORS request`）都**没机会抢答**。
用户已拍板**前端同源部署** ⇒ **不需要配 allowed origins**（工程里仍没有任何 `CorsConfiguration` / `@CrossOrigin`）。
表里第②步只打了不带 `Origin` 的那一发，**两发都验一下**：

```bash
# ① 不带 Origin（curl 的默认形态）
curl -sD- -o /dev/null -X OPTIONS "$BASE/tasks" | head -8
#   期望 HTTP/1.1 204 + 正好三条 Access-Control-Allow-*，且**没有** Allow / Accept-Patch / Content-Type
# ② 带 Origin + Access-Control-Request-Method（浏览器的真预检形态）
curl -sD- -o /dev/null -X OPTIONS "$BASE/tasks" \
     -H 'Origin: http://localhost:5173' -H 'Access-Control-Request-Method: POST' \
     -H 'Access-Control-Request-Headers: content-type' | head -8
#   期望同样 204 + 那三条（V8d 之前这一发是 403 Invalid CORS request）
```

⚠ **这条清单刻意不含 5 个端点**（要真测试集 / 真等价清单 / 作业在跑的时间窗）：
`POST /tasks/:id/testsets`、`POST …/testsets/:tsId/evaluate`、`PUT /tasks/:id/equivalence`、
`GET …/equivalence/suggest`、`POST /tasks/:id/cancel` ⇒ 留到 §8 的前端真机联调里点。
它们的形状已由 golden 的 **L 段 182 例**逐字节钉住，冒烟只验「宿主环境里能不能真跑通」。

---

## 7. nginx 灰度切换（E 组：整条前缀一次切）

施工图见 `docs/02-api-contract.md` §7.6 的 nginx 块（**E 组**）。核心两行：

```nginx
# ★ E 组：vector-qa 的 19 个端点全部实现 ⇒ 整条前缀切到 Java
location /api/vector-qa/ {
    proxy_pass http://127.0.0.1:3100;
    proxy_http_version 1.1;
    proxy_set_header Host              $host;
    proxy_set_header X-Real-IP         $remote_addr;
    proxy_set_header X-Forwarded-For   $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    client_max_body_size 25m;          # ⚠ 必须 > 20m，让 413 由 Java 来报
    proxy_read_timeout 600s;           # 一次质检/评测可能很久；上传大 xlsx 也要留余量
    # ⚠ **不要**在这里 add_header Access-Control-Allow-* —— Java 侧自己在 OPTIONS 上写
    #    204 + 三条头，叠加会让浏览器看到重复的 Allow-Origin 而直接拒
}
location /api/ { proxy_pass http://NODE_UPSTREAM; }   # 其余仍走 Node
```

切换步骤：

```bash
sudo cp /etc/nginx/conf.d/graph-builder.conf /etc/nginx/conf.d/graph-builder.conf.bak-$(date +%F-%H%M)
sudo $EDITOR /etc/nginx/conf.d/graph-builder.conf      # 把上面那条 location 加在 /api/ 之前
sudo nginx -t                                          # 必须先过语法
sudo nginx -s reload                                   # 或 systemctl reload nginx
```

⚠ **顺序**：`location /api/vector-qa/` 必须**排在** `location /api/` 之前（前缀匹配取最长命中，
但同一文件里的书写顺序决定了正则 location 的优先级；写成前缀 location 时最长前缀优先，
保险起见还是按上面顺序写）。

⚠ **切换窗口内不要有在跑的作业**：切换本身是原子的（reload 不断连接），但**双跑不是**——
如果 Node 侧还有请求进来，两侧的 `prune` 会互删任务目录。切完立刻看 Node 的 access log
应当**不再有** `/api/vector-qa/` 的请求。

切换后 60 秒验收：

```bash
# 从网关外面打（不是直接打 3100），验的是整条链
GW=https://<你的域名>
curl -s "$GW/api/vector-qa/env" | head -c 200
curl -sD- -o /dev/null -X OPTIONS "$GW/api/vector-qa/tasks" | head -8
#   期望 204 + 三条 CORS 头，**每条只出现一次**（出现两次就是网关也在注入），
#        且**没有 `Allow`**（有就是 V8d 的 `vectorQaOptionsFilter` 没生效，见 §10）
curl -s "$GW/api/vector-qa/tasks" | head -c 200
curl -s -o /dev/null -w '%{http_code} %{content_type}\n' "$GW/api/vector-qa/nope"
#   期望 404 application/json;charset=utf-8   ← 分号后**没有**空格
```

---

## 8. 前端真机联调（最后一步）

前端**一行都不改**：`web/src/pages/VectorQa/*` + `web/src/api/vectorQa.ts`
（**2279 行 / 39 个 interface**）。打开页面按真实使用顺序点一遍：

1. **上传** `.xlsx` → 任务列表出现新卡片（`createdAt` 倒序，新的在最前）。
2. **字段配置** → 先「校验」（dryRun 的 `validation` / `preview` / `intent` 三面都要渲染出来）再保存。
3. **向量化** → 进度条走 `activity.embedding`（`position 0` = 正在执行）；跑完变 `ready`。
4. **库内质检** → 运行详情、11 张明细表分页、**列序**与前端表头一致（列序就是契约）。
5. **CSV 导出** → 文件名中文不乱码（靠 `filename*=UTF-8''…` 那段）、Excel 打开无乱码（BOM）、行尾 CRLF。
6. **相似度矩阵下载** → 大文件能流式下完（`Content-Length` 对得上）。
7. **测试集上传 + 库外评测**（`POST /tasks/:id/testsets`、`POST …/testsets/:tsId/evaluate`）——
   冒烟清单里**没有**这两个，必须在这里点。
8. **等价 ID**：`GET …/equivalence/suggest` 出建议 → `PUT /tasks/:id/equivalence` 保存 →
   再跑一次质检，看等价组是否生效。
9. **取消**：起一次长作业，在它真跑起来的时间窗里点取消 →
   期望 `POST /tasks/:id/cancel` 返回 `{embedding,testsets,runs}` 三个计数，
   详情里 `activity` 的位置号消失、运行记录变 `cancelled`。
10. **删除**：`DELETE /tasks/:id` → 卡片消失；正在跑的作业要先被收干净
    （`deleteTaskFully` = SIGTERM → 5 s → SIGKILL → 删目录）。
11. **浏览器 Network 面板**逐条核对：状态码、两条 `Content-Type` 的空格差异、
    `OPTIONS` 预检是 **204** 且 CORS 头**不重复**、413 的壳是
    `{success:false,error:{code:"REQUEST_TOO_LARGE",…}}`。
12. **重启服务**（`systemctl restart`）后刷新页面：上一次没跑完的运行应显示
    `interrupted`「质检过程中服务重启了，请重新发起」，而不是永远转圈的 `running`。

---

## 9. 回滚（秒级）

```bash
sudo cp /etc/nginx/conf.d/graph-builder.conf.bak-<时间戳> /etc/nginx/conf.d/graph-builder.conf
sudo nginx -t && sudo nginx -s reload
systemctl stop graph-builder-java          # ⚠ 先停 Java，别让两侧同时活着
```

- 数据目录是**同一份**，无需迁移；Java 侧写过的 `cancelled` / `interrupted` 终态
  Node 侧照样读得懂（两侧同 schema）。
- ⚠ 回滚**前**确认 Java 侧没有在跑的作业：`pgrep -af VectorQaWorkerMain`。
  有的话先 `systemctl stop graph-builder-java`（V8b 的关停面会把子进程收干净、盘上落 `cancelled`），
  再切网关。
- ⚠ 「501 当回退信号」这条老策略**已失效**：vector-qa 没有任何无条件 501 出口
  （唯一会 501 的是宿主主动排掉 POI 时的**条件性**回落）。回滚只能按**路径**切。

---

## 10. 故障对照表

| 现象 | 大概率原因 | 怎么办 |
| --- | --- | --- |
| `/env` 返回 `enabled:false` | embedding Key 没配到父进程 | 按 `docs/04` §7 配 `llm.provider-keys.*`，重启 |
| 上传 `.xlsx` 返回 501 | 宿主排掉了 POI ⇒ `workbookReader` Bean 没装配 | 加回 POI 依赖（条件装配，见 `docs/04` §6.3） |
| 413 的壳不是 `REQUEST_TOO_LARGE` | 网关 `client_max_body_size` ≤ 20m，先被网关拦了 | 调到 **25m** 再 reload |
| 浏览器报 CORS / 重复 `Allow-Origin` | 网关在 `location` 里也 `add_header` 了 | 删掉网关那三条，Java 侧自己写（`V8d` 起是 `VectorQaOptionsFilter` 写） |
| `OPTIONS /api/vector-qa/…` 返回 **200 + `Allow: GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS`**（往往还带一条空的 `Accept-Patch:`）而不是 **204 + 三条 CORS 头** | 批次 **V8d** 的 `vectorQaOptionsFilter` **没装上或被宿主同名 Bean 覆盖** ⇒ `OPTIONS` 落到 Spring 自己的 `HttpOptionsHandler`（`RequestMappingHandlerMapping.handleNoMatch` 那条路），`dispatch` 一次都不跑。⚠ 真因**不是注解**：spring-webmvc 6.1.14 对「**空** methods 列表 + `OPTIONS` + 非 ERROR 派发」硬编码判**不匹配**，所以「方法级写全 7 个 method」也治不了（`FrameworkServlet.doOptions` 还会**再补一条** `Allow`） | ① `unzip -l $JAR \| grep VectorQaOptionsFilter.class`（§1 的 **3c**）确认在包里；② 确认宿主没用同名 Bean 覆盖 `vectorQaOptionsFilter`（它是第 **27** 个 `@Bean`、也是一个覆盖点）；③ 回归钉 `mvn -B -o -pl graph-builder-server -am test -Dtest=VectorQaOptionsFilterTest`（期望 **9 例**全绿）；④ 别去调 `spring.mvc.dispatch-options-request`（缺省就是 `true`，不是它的锅） |
| 未匹配路径返回 `ORG_GRAPH_ROUTE_NOT_FOUND` | ⚠ **真因通常不是「被指到别的控制器」**：工程设了 `throw-exception-if-no-handler-found: true` + `add-mappings: false`，**没有任何 handler 注册上**时统一由 `GlobalExceptionHandler` 答这个壳（全工程只有这一个 404 壳）。批次 **V8c** 之前正是如此：`VectorQaController` 的类级 + 方法级 `@RequestMapping` 被 Spring **拼接**成 `/api/vector-qa/api/vector-qa/**` ⇒ 19 个端点全部落到这个壳（**已修**，回归钉 `VectorQaControllerMappingTest`） | 先看服务端日志有没有 `No mapping for GET /api/vector-qa/env`：**有** ⇒ 注册路径错了，确认用的是当前源码新打的 fat jar（重新 `mvn -B -o -DskipTests package`）；**没有** ⇒ 才是网关分流的问题。`/api/vector-qa/**` **内部**的 404 必须是 `VECTOR_QA_NOT_FOUND` |
| 跨域前端所有调用都失败，但服务端日志里**一条业务请求都没有** | ~~浏览器的**真预检**被 Spring 的 CORS 层抢答成 **403 `Invalid CORS request`**~~ ⇒ ✅ **已由批次 `V8d` 关闭**（台账 **#277** / `docs/05` §12 **R10** 结案）：`VectorQaOptionsFilter` 在进 `DispatcherServlet` **之前**就答 **204 + 三条 CORS 头**，带不带 `Origin` 都一样。若**仍**看到 `403 Invalid CORS request` ⇒ 与上一条是**同一个真因**（Filter 没生效），**不是**「缺 allowed origins」 | 先按上一条查 Filter（`unzip -l` + 覆盖点 + 9 例回归钉）。用户已拍板**前端同源部署** ⇒ **不要**为此去配 `CorsConfiguration` / `@CrossOrigin`（配了会与 Filter 那三条头叠出**重复头**，浏览器照样拒）。⚠ 也**不要**用网关 `add_header` 绕，同理 |
| CSV / matrix 下载的 `Content-Type` 是 **`text/csv;charset=utf-8`**（分号后**少一个空格**），而契约要 `text/csv; charset=utf-8`；SSE 那条同族（`text/event-stream;charset=utf-8`） | 批次 **V8e** 的 `ContentTypeWriter` **反射静默降级**了 ⇒ 只剩下 Tomcat 归一化后的值。⚠ 真因**不是**「源码用了 `setContentType`」：源码本来就走 `setHeader`，而 **Tomcat 对 `Content-Type` 有特例**（解析成 `contentInfo` 再重新序列化），四条标准 Servlet API **全部归一化** ⇒ 纯 Servlet API **表达不出**带空格的字面量。降级的两种常见诱因：① 容器**不是 Tomcat**（Jetty / Undertow ⇒ 拿不到 `ResponseFacade#response`）；② 升级 Tomcat 后 `ResponseFacade#response` 的字段名或 `getCoyoteResponse()` 的签名变了 | ① `unzip -l $JAR \| grep ContentTypeWriter.class`（§1 的 **3d**）确认在包里；② 确认容器是 Tomcat（`unzip -l $JAR \| grep tomcat-embed-core`，本工程实测 **10.1.31**）；③ 回归钉 `mvn -B -o -pl graph-builder-server -am test -Dtest=ContentTypeWriterTest`（期望 **9 例**全绿；那颗**真 connector** 用例会红 = 反射路径断了）；④ 真要换容器就得给 `ContentTypeWriter` 补一条该容器的反射分支（它**全程反射、零 `org.apache.catalina.*` import**，编译期不绑 Tomcat）。⚠ 影响面**只有那一个空格**（charset 保住了、RFC 9110 OWS 下语义等价），**不影响功能**，但**逐字对拍会红** |
| 关停时**行为全对**、但那行「`[vector-qa] 关停：已取消在跑/排队作业 N 个`」**一行都不出现**（`grep -c` = **0**），且**整个关停阶段无任何日志输出**（连 Spring 自己的 `Shutting down…` 都没有） | 批次 **V8h** 修的**发生顺序**问题又回来了：`logging.register-shutdown-hook` **缺省 `true`** ⇒ `LogbackLoggingSystem` 的 `LoggerContext.stop()` 挂在 Spring `SpringApplicationShutdownHook` 的**第 ③ 步**，而 `destroyMethod = "stop"` 跑在**第 ① 步**（`closeAndWait` 同步关上下文）**里面** ⇒ hook 那一路先抢到作业、`stop()` 数到 **0** **毫秒级返回** ⇒ 上下文立刻关完、logback 在 **t+ε** 被停，而 hook 那一路 **t+5 s** 才写那行 ⇒ **落进死 appender**。⚠ 真因**不是**「日志路径没走到」、也**不是** logback 没 flush（探针 trace 里 `logSink.info CALLED` 明明发生了、`cancelled == 1`）；⚠ 也**不是**下一行那条 `System.Logger` 的桥被拆（那是 `V8e`，两者**同症状、不同病因**） | ① §1 的 **3g** 步：`javap -p /tmp/VQMaint.class \| grep -c roundLatch` 应为 **1**、`grep -cE 'enterRound\|exitRound'` 应为 **2**（= 0 ⇒ 跑的是 V8h 之前的包）；② `wc -l …/service/VectorQaMaintenance.java` 应为 **296**（V8f/V8g 那版 188）、`VectorQaLogSink.java` 应为 **99**；③ 回归钉 `mvn -B -o -pl graph-builder-server -am test -Dtest=VectorQaMaintenanceTest`（期望 **13 例**全绿，含 `theLatePathMustNotReturnBeforeTheShutdownLogLineIsWritten`）；④ 确认宿主**没有覆盖** `vectorQaMaintenance` 这个 Bean（覆盖 ⇒ join 语义消失，顺序得由平台自己保证）；⑤ **别**用「关掉 `logging.register-shutdown-hook`」去修（只是掩盖症状、宿主配置未必跟着改），也**别**把关停日志改成 `System.out.println`（会丢掉时间戳 / 级别 / logger 名与宿主的 appender 路由）；⑥ 通用口径：**关停路径上写日志的代码必须跑在 `context.close()` 里面**，挂在**自己的** JVM hook 上就得自己加一个同族的顺序闩（`docs/04` §5.6 第五条陷阱） |
| 关停时**行为全对**（12 s 内父子全退、盘上 `cancelled` + `已取消` + 无 `pid` 键、子进程消失）但日志里**没有**那行「`[vector-qa] 关停：已取消在跑/排队作业 N 个`」，整个日志文件无任何 shutdown 痕迹（⚠ 与**上一行** `V8h` 那条**同症状**：先按 §1 的 **3g** 步排「发生顺序」，再排这一条「桥被拆」） | 批次 **V8e** 修的那条又回来了：`VectorQaLogSink.SYSTEM` 被换回 `System.Logger` ⇒ 走 `System.Logger → JUL → SLF4JBridgeHandler` **两跳**，而 `LogManager` **自己**注册的关停钩子（`LogManager$Cleaner`）在 JVM 关停时**先** `reset()` 掉所有 JUL handler ⇒ **桥被拆、一个字都不落**。⚠ 真因**不是** logback 没注册 shutdownHook / 没 flush / 走了别的 appender（探针 5 次复现全一致：运行期 `1[SLF4JBridgeHandler]` → 关停时刻 `0[]`，同一时刻直接走 SLF4J 的那条**每次都落**） | ① `grep -n 'System\.getLogger\|LoggerFactory' …/service/VectorQaLogSink.java` 应只看到 `org.slf4j.LoggerFactory`；② 回归钉 `mvn -B -o -pl graph-builder-server -am test -Dtest=VectorQaLogSinkTest`（期望 **4 例**全绿）；③ **别去调** `logging.register-shutdown-hook`（两种取值下结论相同）；④ 通用口径：**关停路径上一律直接用 SLF4J**，别用 `System.Logger` / JUL（⚠ core 侧零第三方依赖那条线要守，core 的 `System.Logger` 刻意不动；`AuditStreamService` / `DeployService` / `SshTunnels` / `MinaSshTunnelTransport` 都不在关停路径上 ⇒ 也刻意不动） |
| 关停时那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」打了**两行**（**同一毫秒**、线程名分别是 `[tor-qa-shutdown]` 与 `[ionShutdownHook]`） | 批次 **V8f** 的**逐 job 认领**（`shutdownClaimed`）被去掉了，或跑的是 **V8f 之前**的 jar：JVM shutdown hook 与 Spring `destroyMethod` 是**两条并发的关停路径**，而 `cancelTaskWork` 对**活跃**运行只置 `cancelled`、**不清** `runActive` ⇒ 两路都数到同一个作业、各打一行、各发一次 SIGTERM、各等一轮 5 s。⚠ 行为**无害**（取消幂等，盘上照样 `cancelled`、子进程照样收干净），但**关停墙钟翻倍**（≈20 s，可能撞上 `TimeoutStopSec`），且与 §5.1 的判据冲突 | ① `grep -c shutdownClaimed …/service/VectorQaJobRegistry.java` 应为 **8**（= 0 ⇒ 认领标志没了）；② 回归钉 `mvn -B -o -pl graph-builder-server -am test -Dtest=VectorQaMaintenanceTest`（期望 **13 例**全绿，含两颗「同毫秒竞速 ⇒ 只取消一次」+ V8g 的「取消不许 pump 起排队那条」+ V8h 的「关停日志必须赶在 logging teardown 之前写完」）；③ **别**给 `cancelInFlight()` 加 `synchronized`「顺手去重」——两条路径会**串行各等一轮** 5 s + 5 s，关停墙钟照样翻倍；④ **别**换成一次性全局闸门（`AtomicBoolean`）——会漏掉两路之间**新排进来**的作业；⑤ 唯一还会双计数的窄口是「**同一个** `taskId` 在两路之间又排进一个**新**作业」，那时多打一行是**据实**的（`cancelAllInFlight()` 的 javadoc 已写明） |
| 关停后**排队那条停在 `queued`**（不是 `cancelled`），或关停瞬间 `pgrep -af VectorQaWorkerMain` **冒出第二个**子进程 | 批次 **V8g** 的「**认领 + 取消在同一次持锁里**」被拆开了（取消循环挪回锁外），或跑的是 **V8g 之前**的 jar ⇒ 取消活跃那条时 waiter 清掉 `runActive`、`pumpRuns()` 把排队那条提起来真启动，而第二轮 `cancelTaskWork` 恰好在 `job.child` 还没赋值那一刻看到它 ⇒ 只置 `cancelled`、一发 `terminate()` 都发不出去 | ① `wc -l …/service/VectorQaJobRegistry.java` 应为 **1280**（V8f 那版 1265）、`grep -c shutdownClaimed` 仍为 **8**；② 回归钉 `mvn -B -o -pl graph-builder-server -am test -Dtest=VectorQaMaintenanceTest` 期望 **13** 例（含 `cancellingTheActiveRunMustNotPumpTheQueuedOne`）；③ ⚠ **别**把 `await(active.exited, …)` 挪进锁里——那是**自锁**（整类会从 ≈11 s 变 **81 s**）；④ ⚠ 这类失败是**间歇**的（≈1/11），**别靠复跑洗绿** |
| 任务一直 `running`、`pgrep` 里没有子进程 | 父进程被硬杀过（hook 没跑） | 重启服务让 `StartupReconciler` 收敛成 `interrupted` |
| 任务一直 `running`、子进程**还在** | 关停面没跑到（`TimeoutStopSec` 太短 / 用了 `kill -9`） | `TimeoutStopSec=60`；优雅停一律用 SIGTERM |
| fork 失败 / 子进程 `ClassNotFoundException` | classpath 探测走到了 `PropertiesLauncher` 那一支但 jar 里没有 | 确认用的是 `mvn package` 出来的 fat jar；exploded 形态走朴素 `-cp`（`docs/04` §8.1 ③） |
| 子进程日志把父进程的消息解析炸了 | 有库直接往 **stdout** 写了东西 | stdout 是 IPC 通道；日志一律走 stderr（脏行会被转进 stderr 缓冲，不会静默丢） |
| `systemctl stop` 卡 ≈10 s 才退 | 正常：SIGTERM → 5 s → SIGKILL → 5 s | 不要为此调小 `TimeoutStopSec` |

---

## 11. 一页检查表（切换当天照着打勾）

```
[ ] 1  mvn -B -o test            → 183 类 / 2009 例全绿
[ ] 2  verify-goldens.sh         → 一致 23 · 漂移 0
[ ] 3  mvn -B -o -DskipTests package → fat jar 45M（V8h 实测 46260917 字节 / 49 个嵌套 jar；V8g 那版 46260286、V8f 那版 46260269）
[ ] 3b javap 验 jar 里的两级注解 → 类级 ["/api/vector-qa"] + 方法级 ["","/**"]（V8c 修复在包里）
[ ] 3c unzip -l 验 Filter 在包里 → BOOT-INF/classes/…/web/VectorQaOptionsFilter.class（V8d 修复在包里）
[ ] 3d unzip -l 验 wire 面在包里 → …/web/ContentTypeWriter.class + …/service/VectorQaLogSink.class（V8e 修复在包里）
[ ] 3e mvn -Dtest=VectorQaMaintenanceTest → Tests run: 13（V8f「只取消一次」两颗 + V8g「取消不许 pump 起排队那条」一颗
                                    + V8h「关停日志必须赶在 logging teardown 之前写完」一颗；整类 ≈11 s，不是卡住）
[ ] 3f javap 验 jar 里的认领标志 → VectorQaJobRegistry$RunJob + $EmbedJob 各有 1 个 shutdownClaimed（V8f 修复在包里）
[ ] 3g javap 验 jar 里的「关停轮次闩」 → VectorQaMaintenance 有 roundLatch ×1 + enterRound/exitRound ×2，源码 296 行（V8h 修复在包里）
[ ] 4  备份 <DATA_DIR>/vector-qa
[ ] 5  前台起服务（PORT=3100）    → /healthz + /api/vector-qa/env 都 200（⚠ env 若 404 见 §10）
[ ] 6  §4 计算子进程 ①–④         → 退出码 1 / 0 / 0 / 143
[ ] 7  §5.1 优雅关停             → 子进程消失 + 盘上 cancelled + **日志里那一行「关停：已取消…」只出现一次（grep -c = 1）**
                                    （日志**一行都没有** ⇒ V8h 的「关停轮次闩」没了（发生顺序）或 V8e 的日志门面 bug；
                                     **打了两行**（同一毫秒）⇒ V8f 的逐 job 认领没了；
                                     **排队那条停在 queued** 或**冒出第二个子进程** ⇒ V8g 的锁边界被拆开，都见 §10）
                                    ⚠ 墙钟可能比 V8g 那版多几秒（stop() 会 join 本轮关停）⇒ sleep 放宽到 15、TimeoutStopSec 仍 60
[ ] 8  §5.3 硬杀父进程           → 子进程 ≤3 s 自己退；重启后收敛成 interrupted
[ ] 9  §6 HTTP 冒烟 ①–⑨         → 状态码/头/壳逐条对上（① 200；② OPTIONS **204 + 三条头、无 Allow**，带 Origin 的真预检同样 204；
                                    ⑦⑧ CSV/matrix 的 Content-Type **分号后必须有那一个空格**）
[ ] 10 systemd 装好（TimeoutStopSec=60）
[ ] 11 nginx E 组 + nginx -t + reload
[ ] 12 从网关外复验 5 条（env / OPTIONS 204 且**无 Allow** / tasks / 404 的 content_type /
                                    CSV 下载的 Content-Type **带那个空格**——⚠ 网关别再改写响应头）
[ ] 13 Node access log 不再有 /api/vector-qa/
[ ] 14 §8 前端 12 步点完（含冒烟不含的那 5 个端点）
[ ] 15 观察 24 h：任务目录无异常删除、无孤儿子进程（pgrep -af VectorQaWorkerMain）
```

出问题的回滚在 §9（秒级，先停 Java 再切网关）。

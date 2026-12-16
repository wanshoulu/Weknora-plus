package com.graphbuilder.server.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vectorqa.VectorQaConfig;
import com.graphbuilder.core.vectorqa.VectorQaRunParams;
import com.graphbuilder.core.vectorqa.VectorQaStore;
import com.graphbuilder.core.vectorqa.VectorQaWorker;
import com.graphbuilder.core.vectorqa.VectorQaWorkerMain;
import com.graphbuilder.server.spi.VectorQaWorkerLauncher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 V6 的 server 侧：{@link VectorQaWorkerLauncher} 的命令行探测、环境净化，
 * 以及两种实现（进程内 / <b>真 fork JVM</b>）的端到端冒烟。
 *
 * <p><b>为什么这些断言不进 golden</b>：Node 侧这半是 {@code routes/vector-qa.js} 里的
 * {@code spawn(process.execPath, …)}，而 golden 的纪律是「子进程不进对拍」
 * （{@code docs/05-vector-qa-migration-plan.md} §7.1 纪律 3）——两侧都直调 worker 主体，
 * 进程边界各自用本语言的测试钉。所以本类是 <b>Java-only</b>，钉的是 §4.4 那张表里
 * 「Java 方案」一列的四件事：classpath 自动探测、env 不继承、stdout 当 IPC、
 * SIGTERM→SIGKILL 的取消语义。
 *
 * <p><b>V8 补齐的那一面</b>：{@code Run} 的 {@code awaitExited} / {@code exit} /
 * {@code terminate} / {@code destroy} 四个方法在 V6 交付时只被<b>用</b>（{@code cancel()}
 * 那条路径）而没被<b>断言</b>——加进 SPI 时它们对既有实现是纯增量，所以什么都没红。
 * 现在两侧都钉住了：{@link #exitSurfaceAndSignalNoOpOnFinishedRuns} 钉
 * 「{@code exit()} 活着给 {@code null}、退出给 {@code Exit.code}」与
 * 「对<b>已退出</b>的进程发信号是空操作」，{@link #terminateKillsALiveForkedChildAndReportsSigterm}
 * 钉「{@code terminate()} 真能打死一个<b>活着的</b> fork 子进程、且 {@code exit()} 报
 * {@code SIGTERM} 而不是退出码」。语料仍是那三个 ID / 六条文本——杀一个刚 fork 出来的
 * 子 JVM 不需要它跑完，所以这一面<b>不必</b>再留给宿主机手工冒烟。
 *
 * <p>⚠ <b>真 fork 在测试里走的是朴素 {@code -cp} 那一支</b>：surefire 的
 * {@code java.class.path} 是单个 {@code surefirebooter*.jar}，但那个 jar 里<b>没有</b>
 * {@value ForkedJvmVectorQaWorker#PROPERTIES_LAUNCHER_ENTRY} ⇒
 * {@link ForkedJvmVectorQaWorker#springBootFatJar} 判假。这正是探测里「往 jar 里看一眼」
 * 那一条存在的理由：只看条目数的话，测试环境会拼出一条 {@code PropertiesLauncher}
 * 命令然后 {@code ClassNotFoundException}，fat jar 场景与测试场景就永远只能验一个。
 */
@DisplayName("vector-qa 计算子进程启动器：classpath 探测 / 环境净化 / 进程内与真 fork 冒烟")
class VectorQaWorkerLauncherTest {

    /** 13 位时间戳 + 6 位十六进制，过得了 {@code VectorQaIds.validSubId}。 */
    private static final String RUN_ID = "1794478000000-abc123";

    private static final String TASK_ID = "vq-1794478000000-abc123";

    /** 两列（一问一答）的最小配置；worker 自己会 {@code normalize}，所以给原始形状就够。 */
    private static final String CONFIG_JSON =
            "{\"fields\":[{\"column\":\"问题\",\"kind\":\"query\",\"separators\":[],"
                    + "\"inLibrary\":false,\"asQuery\":true},"
                    + "{\"column\":\"答案\",\"kind\":\"answer\",\"separators\":[],"
                    + "\"inLibrary\":true,\"asQuery\":false}]}";

    /** 三个 ID × 一问一答 = 六条文本（够跑完十一张明细表，又小到 fork 冷启开销可忽略）。 */
    private static final String IDS_JSON = "["
            + "{\"id\":\"A\",\"name\":\"甲\",\"texts\":["
            + "{\"text\":\"怎么开户\",\"kind\":\"query\",\"kinds\":[\"query\"],\"fields\":[\"问题\"]},"
            + "{\"text\":\"开户流程\",\"kind\":\"answer\",\"kinds\":[\"answer\"],\"fields\":[\"答案\"]}]},"
            + "{\"id\":\"B\",\"name\":\"乙\",\"texts\":["
            + "{\"text\":\"如何办理\",\"kind\":\"query\",\"kinds\":[\"query\"],\"fields\":[\"问题\"]},"
            + "{\"text\":\"身份证\",\"kind\":\"answer\",\"kinds\":[\"answer\"],\"fields\":[\"答案\"]}]},"
            + "{\"id\":\"C\",\"name\":\"丙\",\"texts\":["
            + "{\"text\":\"怎么销户\",\"kind\":\"query\",\"kinds\":[\"query\"],\"fields\":[\"问题\"]},"
            + "{\"text\":\"销户流程\",\"kind\":\"answer\",\"kinds\":[\"answer\"],\"fields\":[\"答案\"]}]}]";

    private static final List<String> TEXTS =
            List.of("怎么开户", "开户流程", "如何办理", "身份证", "怎么销户", "销户流程");

    private static final List<double[]> ROWS = List.of(
            new double[]{1, 0, 0}, new double[]{0, 1, 0}, new double[]{0.9, 0.1, 0},
            new double[]{0, 0, 1}, new double[]{0.1, 0.9, 0}, new double[]{0, 0.2, 0.8});

    @TempDir
    Path tempDir;

    /**
     * {@code PropertiesLauncher} 在 fat jar 里的条目名——<b>字面量</b>，故意不引
     * {@code ForkedJvmVectorQaWorker.PROPERTIES_LAUNCHER_ENTRY}：拿被测常量当期望值的话，
     * 常量被改错一层包（少一个 {@code launch}）时 fixture 与断言会<b>一起</b>跟着错，
     * 测试照样绿。
     */
    private static final String LAUNCHER_ENTRY =
            "org/springframework/boot/loader/launch/PropertiesLauncher.class";

    @Test
    @DisplayName("命令行：fat jar 走 PropertiesLauncher + -Dloader.main，其余走朴素 -cp 主类")
    void commandPicksLauncherByClasspathShape() throws IOException {
        Path fatJar = jar("fat.jar", LAUNCHER_ENTRY);
        Path plainJar = jar("plain.jar", "com/example/Main.class");
        Path taskDir = Path.of("/data/vector-qa", TASK_ID);

        assertThat(ForkedJvmVectorQaWorker.command("/opt/java/bin/java", fatJar.toString(),
                "-Xmx256m -XX:TieredStopAtLevel=1", taskDir, RUN_ID))
                .as("单个 Spring Boot fat jar ⇒ -Dloader.main 排在启动器之前")
                .containsExactly("/opt/java/bin/java", "-Xmx256m", "-XX:TieredStopAtLevel=1",
                        "-cp", fatJar.toString(),
                        "-Dloader.main=com.graphbuilder.core.vectorqa.VectorQaWorkerMain",
                        "org.springframework.boot.loader.launch.PropertiesLauncher",
                        taskDir.toString(), RUN_ID);
        assertThat(ForkedJvmVectorQaWorker.command("/opt/java/bin/java", plainJar.toString(),
                "", taskDir, RUN_ID))
                .as("普通 jar ⇒ 朴素 -cp + 主类，jvmArgs 为空时一个参数都不加")
                .containsExactly("/opt/java/bin/java", "-cp", plainJar.toString(),
                        "com.graphbuilder.core.vectorqa.VectorQaWorkerMain",
                        taskDir.toString(), RUN_ID);
        String exploded = tempDir.resolve("classes") + File.pathSeparator + plainJar;
        assertThat(ForkedJvmVectorQaWorker.command("/opt/java/bin/java", exploded,
                ForkedJvmVectorQaWorker.DEFAULT_JVM_ARGS, taskDir, RUN_ID))
                .as("多条目（IDE / mvn spring-boot:run / surefire booter + 目录）⇒ 朴素 -cp")
                .containsExactly("/opt/java/bin/java", "-Xshare:auto", "-XX:TieredStopAtLevel=1",
                        "-cp", exploded, "com.graphbuilder.core.vectorqa.VectorQaWorkerMain",
                        taskDir.toString(), RUN_ID);
        assertThat(ForkedJvmVectorQaWorker.command("/opt/java/bin/java", null, "", taskDir, RUN_ID))
                .as("classpath 为 null ⇒ -cp 后面跟<b>空串</b>（不是 \".\"：那会把子进程的工作目录"
                        + "当成类路径，跑出一条与父进程完全不同的 ClassNotFoundException）")
                .containsExactly("/opt/java/bin/java", "-cp", "",
                        "com.graphbuilder.core.vectorqa.VectorQaWorkerMain",
                        taskDir.toString(), RUN_ID);
        assertThat(ForkedJvmVectorQaWorker.splitJvmArgs("  -Xmx256m   -Xshare:auto  "))
                .as("按空白切：首尾空白与<b>连续空格</b>都不产生空参数（配置口是单个字符串）")
                .containsExactly("-Xmx256m", "-Xshare:auto");
        assertThat(ForkedJvmVectorQaWorker.splitJvmArgs(null)).isEmpty();
        assertThat(ForkedJvmVectorQaWorker.splitJvmArgs("   ")).isEmpty();
    }

    @Test
    @DisplayName("fat jar 探测要往 jar 里看一眼：surefire 的 booter jar 也是「单个 jar」")
    void fatJarDetectionLooksInsideTheJar() throws IOException {
        Path fatJar = jar("detect-fat.jar", "BOOT-INF/classes/", LAUNCHER_ENTRY);
        Path plainJar = jar("detect-plain.jar", "com/example/Main.class");
        assertThat(ForkedJvmVectorQaWorker.springBootFatJar(fatJar.toString())).isTrue();
        assertThat(ForkedJvmVectorQaWorker.springBootFatJar(plainJar.toString()))
                .as("单个 jar 但没有启动器条目 ⇒ 判假")
                .isFalse();
        assertThat(ForkedJvmVectorQaWorker.springBootFatJar(
                fatJar + File.pathSeparator + plainJar)).as("多条目 ⇒ 判假").isFalse();
        assertThat(ForkedJvmVectorQaWorker.springBootFatJar(tempDir.resolve("缺席.jar").toString()))
                .as("文件不存在 ⇒ 判假而不是抛")
                .isFalse();
        assertThat(ForkedJvmVectorQaWorker.springBootFatJar(null)).isFalse();
        assertThat(ForkedJvmVectorQaWorker.classPathEntries(
                "a" + File.pathSeparator + File.pathSeparator + "b")).containsExactly("a", "b");
    }

    @Test
    @DisplayName("子进程环境只透传 PATH / JAVA_HOME / LANG：八个模型 Key 一个都进不去")
    void childEnvironmentDropsEveryModelKey() {
        Map<String, String> inherited = new LinkedHashMap<>();
        inherited.put("PATH", "/usr/bin");
        inherited.put("JAVA_HOME", "/opt/java");
        inherited.put("LANG", "C.UTF-8");
        inherited.put("HOME", "/root");
        inherited.put("MODEL_MODE", "offline");
        ForkedJvmVectorQaWorker.CLEARED_KEYS.forEach(key -> inherited.put(key, "sk-不该漏出去"));

        Map<String, String> child = ForkedJvmVectorQaWorker.childEnvironment(inherited);

        assertThat(child).containsOnlyKeys("PATH", "JAVA_HOME", "LANG");
        assertThat(child).containsEntry("PATH", "/usr/bin").containsEntry("JAVA_HOME", "/opt/java");
        assertThat(child)
                .as("Node 侧是「清空成空串」，Java 侧是「根本不存在」⇒ 结构性保证")
                .doesNotContainKeys(ForkedJvmVectorQaWorker.CLEARED_KEYS.toArray(new String[0]));
        assertThat(child.values()).doesNotContain("sk-不该漏出去");
        assertThat(ForkedJvmVectorQaWorker.CLEARED_KEYS)
                .as("与 routes/vector-qa.js 的 CLEARED_KEYS 逐条对齐")
                .containsExactly("QWEN_KEY", "DEEPSEEK_KEY", "KIMI_KEY", "GLM_KEY", "VOLCANO_KEY",
                        "SILICONFLOW_KEY", "QWEN_EMBEDDING_API_KEY", "LLM_KEY");

        ProcessBuilder builder = new ProcessBuilder("/opt/java/bin/java", "-version");
        builder.environment().put("LLM_KEY", "sk-不该漏出去");
        builder.environment().put("HOME", "/root");
        ForkedJvmVectorQaWorker.applyChildEnvironment(builder);
        assertThat(builder.environment().keySet())
                .as("ProcessBuilder 缺省<b>继承父进程的全部环境</b> ⇒ 不 clear 就等于把八个 Key 交出去")
                .isSubsetOf("PATH", "JAVA_HOME", "LANG");
        assertThat(builder.environment())
                .doesNotContainKeys(ForkedJvmVectorQaWorker.CLEARED_KEYS.toArray(new String[0]))
                .doesNotContainKey("HOME");
        assertThat(builder.command())
                .as("净化环境不许动命令行")
                .containsExactly("/opt/java/bin/java", "-version");
    }

    @Test
    @DisplayName("stderr 截在 4096 字符（截尾不截头）+ stdout 的脏行严格解析并转进 stderr")
    void stderrCaptureStopsAtTheCap() {
        ForkedJvmVectorQaWorker.StderrCapture capture = new ForkedJvmVectorQaWorker.StderrCapture();
        capture.append("x".repeat(VectorQaWorkerLauncher.STDERR_CAPTURE_CHARS - 10));
        capture.append("ABCDEFGHIJ" + "y".repeat(90));
        assertThat(capture.text()).hasSize(VectorQaWorkerLauncher.STDERR_CAPTURE_CHARS);
        assertThat(capture.text())
                .as("截断发生在<b>尾部</b>：只剩这 10 个字符时留下的是 chunk 的<b>头</b> 10 个"
                        + "（首尾同字的填充块分不清头截还是尾截，所以这里用可区分的字节块）")
                .endsWith("ABCDEFGHIJ");
        capture.append("z");
        assertThat(capture.text()).as("到顶之后一个字都不再加").hasSize(
                VectorQaWorkerLauncher.STDERR_CAPTURE_CHARS);
        assertThat(new ForkedJvmVectorQaWorker.StderrCapture().text()).isEmpty();

        assertThat(ForkedJvmVectorQaWorker.tryParse("{\"type\":\"done\"} 尾巴"))
                .as("严格解析：第一个 JSON 值之后还有多余内容 ⇒ null"
                        + "（宽松读只吃第一个值，会把半截行当成一条正常消息放过去）")
                .isNull();
        assertThat(ForkedJvmVectorQaWorker.tryParse("")).as("空串 ⇒ null").isNull();
        assertThat(ForkedJvmVectorQaWorker.tryParse("不是 JSON")).as("纯文本 ⇒ null").isNull();
        assertThat(ForkedJvmVectorQaWorker.tryParse("{\"type\":\"done\"}").path("type").asText())
                .as("一行一条紧凑 JSON ⇒ 正常解析")
                .isEqualTo("done");

        ForkedJvmVectorQaWorker.StderrCapture dirty = new ForkedJvmVectorQaWorker.StderrCapture();
        ArrayNode received = Json.arr();
        ForkedJvmVectorQaWorker.handleStdoutLine("子进程不小心打的日志", received::add, dirty);
        ForkedJvmVectorQaWorker.handleStdoutLine("   ", received::add, dirty);
        ForkedJvmVectorQaWorker.handleStdoutLine("{\"type\":\"progress\",\"done\":1,\"total\":2}",
                received::add, dirty);
        ForkedJvmVectorQaWorker.handleStdoutLine("{\"type\":\"done\"}", received::add, dirty);
        ForkedJvmVectorQaWorker.handleStdoutLine("{\"type\":\"done\"}", null, dirty);
        assertThat(dirty.text())
                .as("脏行必须转进 stderr 缓冲——那是「子进程往 stdout 打了日志」唯一的排障线索")
                .contains("[stdout 不是 JSON] 子进程不小心打的日志");
        assertThat(received)
                .as("空白行不算消息、脏行不算消息 ⇒ 只有两条真消息（listener 为 null 那次不抛也不记）")
                .hasSize(2);
        assertThat(received.get(0).path("type").asText()).isEqualTo("progress");
        assertThat(received.get(1).path("type").asText()).isEqualTo("done");
    }

    @Test
    @DisplayName("进程内：失败 ⇒ 退出码 1 + {type:error} + 盘上补出 failed 终态（pid 键消失）")
    void inProcessFailureWritesTerminalRun() throws Exception {
        Path dir = taskDir("in-process-failed", false);
        ArrayNode messages = Json.arr();
        VectorQaWorkerLauncher.Run run =
                new InProcessVectorQaWorker().launch(dir, RUN_ID, messages::add);

        assertThat(run.await()).isEqualTo(VectorQaWorkerMain.EXIT_FAILED);
        assertThat(run.alive()).isFalse();
        assertThat(messages).hasSize(1);
        assertThat(Json.write(messages.get(0))).isEqualTo(Json.write(errorMessage(
                VectorQaWorker.ERROR_TASK_INCOMPLETE)));
        assertFailedRunRecord(dir);
        assertThat(run.stderrTail())
                .as("console.error(e.stack || e.message) 的对位")
                .contains(VectorQaWorker.ERROR_TASK_INCOMPLETE);
    }

    @Test
    @DisplayName("进程内：成功 ⇒ 退出码 0 + 进度若干 + 最后一条 {type:done} + 盘上 done 终态")
    void inProcessSuccessSendsProgressThenDone() throws Exception {
        Path dir = taskDir("in-process-done", true);
        ArrayNode messages = Json.arr();
        VectorQaWorkerLauncher.Run run =
                new InProcessVectorQaWorker().launch(dir, RUN_ID, messages::add);

        assertThat(run.await()).isEqualTo(VectorQaWorkerMain.EXIT_OK);
        assertProgressThenDone(messages);
        assertDoneRunRecord(dir);
        assertThat(run.stderrTail()).as("成功路径一个字都不写 stderr").isEmpty();
    }

    /**
     * <b>真 fork 冒烟</b>（§12 OQ-1 的验收项之一）：起一个真的子 JVM，
     * 验「朴素 {@code -cp} 那一支能起来 + stdout 的 JSON Lines 真是 IPC 通道 +
     * 退出码能拿回来 + 环境净化之后子进程照常跑」。
     */
    @Test
    @DisplayName("真 fork：失败 ⇒ 子进程退出码 1，error 消息从 stdout 的一行 JSON 回来")
    void forkedFailureCarriesExitCodeAndErrorLineOnStdout() throws Exception {
        Path dir = taskDir("forked-failed", false);
        ArrayNode messages = Json.arr();
        VectorQaWorkerLauncher.Run run =
                new ForkedJvmVectorQaWorker().launch(dir, RUN_ID, messages::add);

        assertThat(run.await()).isEqualTo(VectorQaWorkerMain.EXIT_FAILED);
        assertThat(run.alive()).isFalse();
        assertThat(messages).as("stdout 上恰好一行 {type:error}").hasSize(1);
        assertThat(messages.get(0).path("type").asText()).isEqualTo(VectorQaWorkerMain.MESSAGE_ERROR);
        assertThat(messages.get(0).path("message").asText())
                .isEqualTo(VectorQaWorker.ERROR_TASK_INCOMPLETE);
        assertFailedRunRecord(dir);
        assertThat(run.stderrTail()).as("子进程的栈从 stderr 收回来（前 4096 字符）").isNotEmpty();
        run.cancel();
        assertThat(run.alive()).as("对已退出的进程 cancel 是空操作").isFalse();
    }

    /** <b>真 fork 冒烟</b>：顺利跑完一次质检，进度事件与终态都从子进程回来。 */
    @Test
    @DisplayName("真 fork：成功 ⇒ 子进程退出码 0 + 进度事件 + {type:done} + 盘上 done 终态")
    void forkedSuccessSendsProgressThenDone() throws Exception {
        Path dir = taskDir("forked-done", true);
        ArrayNode messages = Json.arr();
        VectorQaWorkerLauncher.Run run =
                new ForkedJvmVectorQaWorker().launch(dir, RUN_ID, messages::add);

        assertThat(run.await()).isEqualTo(VectorQaWorkerMain.EXIT_OK);
        assertProgressThenDone(messages);
        assertDoneRunRecord(dir);
        assertThat(Files.exists(VectorQaStore.matrixFile(dir)))
                .as("首次 + 未排除任何 ID ⇒ 任务级 similarity-matrix.csv 落地")
                .isTrue();
    }

    /**
     * {@code Run} 的四个「生命周期」方法在<b>已退出</b>的运行上的口径（两种实现都要过）。
     *
     * <p>⚠ 「对已退出的进程发信号是空操作」不是客套话：{@code Forked.signal} 先把
     * {@code sentSignal} 记下<b>再</b>发信号，而 {@code exit()} 是
     * {@code sentSignal == null ? Exit.code(…) : Exit.signal(…)}——少了
     * {@code if (!process.isAlive()) return} 那道闸，登记处 {@code finalizeRun} 的兜底文案就会把
     * worker <b>自己写好的</b> {@code done} / {@code failed} 之外的情况报成
     * 「计算子进程异常退出（SIGKILL）」。Node 侧 {@code child.kill()} 对已退出的进程同样什么都不发生。
     */
    @Test
    @DisplayName("SPI 生命周期（一）：exit() 活着给 null、退出给 Exit.code；"
            + "terminate / destroy / cancel 对已退出的进程是空操作")
    void exitSurfaceAndSignalNoOpOnFinishedRuns() throws Exception {
        Map<String, VectorQaWorkerLauncher> launchers = new LinkedHashMap<>();
        launchers.put("in-process", new InProcessVectorQaWorker());
        launchers.put("forked", new ForkedJvmVectorQaWorker());
        for (Map.Entry<String, VectorQaWorkerLauncher> entry : launchers.entrySet()) {
            String label = entry.getKey();
            Path dir = taskDir("exit-surface-" + label, false);
            VectorQaWorkerLauncher.Run run = entry.getValue().launch(dir, RUN_ID, message -> { });

            assertThat(run.await()).as("%s 的退出码", label)
                    .isEqualTo(VectorQaWorkerMain.EXIT_FAILED);
            assertThat(run.alive()).as("%s 已经退出", label).isFalse();

            VectorQaWorkerLauncher.Exit exit = run.exit();
            assertThat(exit).as("%s 的 exit()", label).isNotNull();
            assertThat(exit.code()).as("%s 的退出码面", label)
                    .isEqualTo(VectorQaWorkerMain.EXIT_FAILED);
            assertThat(exit.signal()).as("%s：worker 自己退出 ⇒ 不报信号", label).isNull();
            assertThat(run.awaitExited(1L)).as("%s：已退出 ⇒ 多短的预算都是 true", label).isTrue();

            run.terminate();
            run.destroy();
            run.cancel();
            assertThat(run.exit()).as("%s：发过三个信号之后 exit() 一个字都不能变", label)
                    .isEqualTo(exit);
            assertThat(run.alive()).as("%s：信号不会把死进程复活", label).isFalse();
        }
    }

    /**
     * {@code terminate()} 对一个<b>活着的</b> fork 子进程真的下手，且 {@code exit()} 报的是
     * <b>信号名</b>而不是退出码——JVM 拿不到「子进程被哪个信号打死」（{@code Process.exitValue()}
     * 只会给 {@code 143}），只能记「<b>本进程</b>发过哪个」。这道取舍直接决定登记处那句兜底文案
     * 是「计算子进程异常退出（SIGTERM）」而不是「（退出码 143）」，也就直接对上 Node 的
     * {@code child.on('close', (code, signal) => …)}。
     *
     * <p>⚠ 语料<b>不需要</b>跑完：{@code ProcessBuilder.start()} 返回时子 JVM 才刚被 fork 出来，
     * 冷启要几十毫秒 ⇒ 那一刻它必然活着（这条断言写在下面，真变假了说明语料被改小了）。
     */
    @Test
    @DisplayName("SPI 生命周期（二）：terminate() 打死一个活着的 fork 子进程，exit() 报 SIGTERM 且 code 为 null")
    void terminateKillsALiveForkedChildAndReportsSigterm() throws Exception {
        Path dir = taskDir("terminate-live", true);
        VectorQaWorkerLauncher.Run run =
                new ForkedJvmVectorQaWorker().launch(dir, RUN_ID, message -> { });

        assertThat(run.alive())
                .as("子 JVM 刚 fork 出来、冷启要几十毫秒 ⇒ 这一刻必然活着")
                .isTrue();
        assertThat(run.exit()).as("活着的时候 exit() 给 null").isNull();
        assertThat(run.awaitExited(1L)).as("还活着 ⇒ 1 ms 的预算等不到").isFalse();

        run.terminate();

        assertThat(run.awaitExited(30_000L)).as("SIGTERM 之后子进程必须真的退出").isTrue();
        assertThat(run.alive()).isFalse();
        VectorQaWorkerLauncher.Exit exit = run.exit();
        assertThat(exit).isNotNull();
        assertThat(exit.signal()).as("本进程发过 SIGTERM ⇒ 报信号名").isEqualTo("SIGTERM");
        assertThat(exit.code())
                .as("报信号时 code 必须是 null（与 Node 的 close(code, signal) 同形：两者恰有一个非空）")
                .isNull();
    }

    // ── 断言助手 ──

    /** 首条是进度、末条进度满足 {@code done === total}、再往后只有一条 {@code {type:'done'}}。 */
    private static void assertProgressThenDone(ArrayNode messages) {
        assertThat(messages).as("至少一条进度 + 一条 done").hasSizeGreaterThanOrEqualTo(2);
        assertThat(messages.get(0).path("type").asText()).isEqualTo(VectorQaWorker.MESSAGE_PROGRESS);
        assertThat(messages.get(messages.size() - 1).path("type").asText())
                .isEqualTo(VectorQaWorkerMain.MESSAGE_DONE);
        JsonNode lastProgress = null;
        for (JsonNode message : messages) {
            if (VectorQaWorker.MESSAGE_PROGRESS.equals(message.path("type").asText())) {
                lastProgress = message;
            }
        }
        assertThat(lastProgress).isNotNull();
        assertThat(lastProgress.path("done").asInt())
                .as("最后一条进度是 done === total（节流那条口径的出口）")
                .isEqualTo(lastProgress.path("total").asInt());
        assertThat(lastProgress.path("total").asInt()).as("语料是六条文本").isEqualTo(TEXTS.size());
    }

    private void assertDoneRunRecord(Path dir) {
        JsonNode record = readRun(dir);
        assertThat(record.path("status").asText()).isEqualTo(VectorQaWorker.STATUS_DONE);
        assertThat(record.path("error").isNull()).as("error 置 null（键恒在）").isTrue();
        assertThat(record.has("pid")).as("终态删掉 pid 键").isFalse();
        assertThat(record.path("finishedAt").isNull()).isFalse();
        assertThat(record.path("detailCounts").size()).as("库内质检是十一张明细表").isEqualTo(11);
    }

    private void assertFailedRunRecord(Path dir) {
        JsonNode record = readRun(dir);
        assertThat(record.path("status").asText()).isEqualTo(VectorQaWorkerMain.STATUS_FAILED);
        assertThat(record.path("error").asText()).isEqualTo(VectorQaWorker.ERROR_TASK_INCOMPLETE);
        assertThat(record.path("finishedAt").isNull()).isFalse();
        assertThat(record.has("pid")).as("失败终态同样删掉 pid 键").isFalse();
    }

    private JsonNode readRun(Path dir) {
        JsonNode record = new VectorQaStore(tempDir).readJsonSafe(VectorQaStore.runFile(dir, RUN_ID));
        assertThat(record).as("运行记录读得回来").isNotNull();
        return record;
    }

    private static ObjectNode errorMessage(String message) {
        ObjectNode error = Json.obj();
        error.put("type", VectorQaWorkerMain.MESSAGE_ERROR);
        error.put("message", message);
        return error;
    }

    // ── 现场：一个最小但完整的任务目录（三个 ID / 六条文本 / 三维向量）──

    /**
     * @param complete {@code false} 时只写运行记录 ⇒ worker 撞「任务数据不完整」，
     *                 正好用来验失败终态与退出码 1
     */
    private Path taskDir(String name, boolean complete) {
        Path dir = tempDir.resolve(name);
        VectorQaStore store = new VectorQaStore(tempDir);
        ObjectNode run = Json.obj();
        run.put("runId", RUN_ID);
        run.put("type", "check");
        run.putNull("testsetId");
        run.put("status", "queued");
        run.set("params", VectorQaRunParams
                .normalizeRunParams(Json.obj(), VectorQaConfig.normalize(config()), "check")
                .params().toJson());
        run.putNull("equivalence");
        run.putNull("intent");
        run.put("createdAt", store.nowIso());
        run.putNull("startedAt");
        run.putNull("finishedAt");
        run.putNull("error");
        store.writeJsonAtomic(VectorQaStore.runFile(dir, RUN_ID), run);
        if (!complete) {
            return dir;
        }
        ObjectNode task = Json.obj();
        task.put("taskId", TASK_ID);
        task.put("fileName", "smoke.xlsx");
        task.put("name", "冒烟语料");
        task.put("status", "ready");
        task.put("createdAt", store.nowIso());
        task.set("config", config());
        store.writeJsonAtomic(VectorQaStore.taskFile(dir), task);

        ObjectNode texts = Json.obj();
        texts.set("ids", Json.read(IDS_JSON));
        texts.putArray("invalidRows");
        texts.put("blankRows", 0);
        store.writeJsonAtomic(VectorQaStore.textsFile(dir), texts);
        store.writeVectors(dir, 3, TEXTS, ROWS);
        return dir;
    }

    private static JsonNode config() {
        return Json.read(CONFIG_JSON);
    }

    private Path jar(String name, String... entries) throws IOException {
        Path file = tempDir.resolve(name);
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            for (String entry : entries) {
                zip.putNextEntry(new ZipEntry(entry));
                if (!entry.endsWith("/")) {
                    zip.write(new byte[]{(byte) 0xca, (byte) 0xfe});
                }
                zip.closeEntry();
            }
        }
        return file;
    }
}

package com.graphbuilder.server.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.spi.VectorQaWorkerLauncher;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipFile;

/**
 * {@link VectorQaWorkerLauncher} 的<b>生产实现</b>：fork 一个 JVM 跑
 * {@code com.graphbuilder.core.vectorqa.VectorQaWorkerMain}，对应 Node 的
 * {@code spawn(process.execPath, [WORKER, taskDir, runId])}（批次 V6）。
 *
 * <p><b>四条照抄 Node 的口径</b>（{@code docs/05-vector-qa-migration-plan.md} §4.4）：
 * <ol>
 *   <li><b>classpath 自动探测</b>：{@code java.class.path} 是<b>单个 Spring Boot fat jar</b>
 *       ⇒ {@code -cp <该 jar> -Dloader.main=<主类> …PropertiesLauncher}；否则
 *       （IDE 的 exploded classes、{@code mvn spring-boot:run}、surefire 的 booter jar）
 *       ⇒ 朴素 {@code -cp <java.class.path> <主类>}。参数恒为 {@code <taskDir> <runId>}；</li>
 *   <li><b>环境变量不继承</b>：{@code environment().clear()} 之后只放
 *       {@link #PASSTHROUGH_ENV} 那三个 ⇒ Node 侧要显式清空的
 *       {@link #CLEARED_KEYS} 八个模型 Key 在 Java 这边<b>天然缺席</b>，
 *       「计算过程不调模型」是<b>结构性保证</b>而不是约定；</li>
 *   <li><b>进度走 stdout 的 JSON Lines</b>：Java 没有 IPC 通道，
 *       {@code VectorQaWorkerMain.stdoutChannel()} 把每条消息写成一行紧凑 JSON。
 *       ⚠ 因此子进程<b>绝不能往 stdout 写别的东西</b>；万一写了（比如某个库直接
 *       {@code System.out.println}），那一行解析不成 JSON，本类把它<b>转进 stderr 缓冲</b>
 *       而不是静默丢掉——V7 的兜底文案要读 stderr 的最后一行，静默丢掉就等于把线索抹了；</li>
 *   <li><b>取消 = SIGTERM → 等 {@value VectorQaWorkerLauncher#KILL_WAIT_MILLIS} ms → SIGKILL</b>。</li>
 * </ol>
 *
 * <p><b>与 Node 的两处刻意差异</b>：① Node 的 {@code stdio} 把 stdout 丢掉
 * （{@code 'ignore'}），Java 必须<b>读干</b> stdout（它现在是 IPC 通道，不读会让子进程写满
 * 管道缓冲区后阻塞）；② 父死子亡在 Node 侧是 {@code process.on('disconnect')}，
 * Java 侧是 worker 自己轮询父 PID（见 {@code VectorQaWorkerMain} 的 {@code ParentRef}）。
 * §4.4 要求的<b>另一道保险</b>（父进程 {@code addShutdownHook} → SIGTERM → 5 s → SIGKILL）
 * 刻意<b>不在本类装</b>：hook 要知道「哪些运行还活着」才有的放矢，那是 V7b 的作业登记处
 * （{@code VectorQaJobRegistry}）的职责；在这里装就得挂一份静态活表，既泄漏 hook 又与
 * 登记处打架。⇒ 本类只保证 {@link Run#cancel()} 的语义正确，由登记处收口。
 * 批次 V8b 起那道保险<b>已经装上</b>：hook 由 {@code VectorQaMaintenance} 装/摘，
 * hook 体调 {@code VectorQaJobRegistry.cancelAllInFlight()}（SIGTERM → 5 s → SIGKILL）。
 *
 * <p><b>取舍</b>：fork JVM 冷启 0.3–1 s/次（Node 是 ~50 ms），但队列本来就是串行单并发，
 * 一次质检动辄几十秒 ⇒ 启动开销可忽略。{@code jvmArgs} 缺省带
 * {@value #DEFAULT_JVM_ARGS} 压启动时间（Spring 的 CDS 归档 + 只跑 C1 编译）。
 */
public final class ForkedJvmVectorQaWorker implements VectorQaWorkerLauncher {

    /** 子进程主类（Node 侧对位物是 {@code tools/vector-qa/worker.js} 这个路径）。 */
    public static final String WORKER_MAIN_CLASS = "com.graphbuilder.core.vectorqa.VectorQaWorkerMain";

    /** fat jar 场景的启动器（§0 OQ-1 拍板：随默认 {@code JarLauncher} 布局一起打进 jar，不用改 pom）。 */
    public static final String PROPERTIES_LAUNCHER_CLASS =
            "org.springframework.boot.loader.launch.PropertiesLauncher";

    /** {@link #PROPERTIES_LAUNCHER_CLASS} 在 jar 里的条目名（探测「这是不是一个 Spring Boot fat jar」）。 */
    public static final String PROPERTIES_LAUNCHER_ENTRY =
            "org/springframework/boot/loader/launch/PropertiesLauncher.class";

    /** {@code -Dloader.main=<主类>}：告诉 {@code PropertiesLauncher} 真正要跑哪个类。 */
    public static final String LOADER_MAIN_PROPERTY = "-Dloader.main=" + WORKER_MAIN_CLASS;

    /** 缺省 JVM 参数（配置口 {@code graph-builder.vector-qa.worker.jvm-args} 属 V7）。 */
    public static final String DEFAULT_JVM_ARGS = "-Xshare:auto -XX:TieredStopAtLevel=1";

    /** 唯一透传给子进程的三个环境变量；其余一律不给（含全部模型 Key）。 */
    public static final List<String> PASSTHROUGH_ENV = List.of("PATH", "JAVA_HOME", "LANG");

    /**
     * Node 侧 {@code CLEARED_KEYS} 的八个模型 Key。
     *
     * <p>⚠ Java 这边<b>不逐个清空</b>（{@link #PASSTHROUGH_ENV} 之外的键根本不透传），
     * 这个表存在的意义是<b>可断言</b>：{@code VectorQaWorkerLauncherTest} 拿它逐条验
     * 「父进程有这八个键时，子进程环境里一个都没有」——Node 侧那条「清空成空串」的
     * 结构性保证在 Java 侧不能悄悄退化成「靠约定」。
     */
    public static final List<String> CLEARED_KEYS = List.of(
            "QWEN_KEY", "DEEPSEEK_KEY", "KIMI_KEY", "GLM_KEY", "VOLCANO_KEY",
            "SILICONFLOW_KEY", "QWEN_EMBEDDING_API_KEY", "LLM_KEY");

    private final String jvmArgs;
    private final long killWaitMillis;
    private final String classPath;
    private final String javaExecutable;

    public ForkedJvmVectorQaWorker() {
        this(DEFAULT_JVM_ARGS, KILL_WAIT_MILLIS);
    }

    public ForkedJvmVectorQaWorker(String jvmArgs, long killWaitMillis) {
        this(jvmArgs, killWaitMillis, System.getProperty("java.class.path"), javaExecutable());
    }

    /** 全参构造器：{@code classPath} 与 {@code javaExecutable} 可注入（对拍与冒烟测试用）。 */
    public ForkedJvmVectorQaWorker(String jvmArgs, long killWaitMillis,
                                   String classPath, String javaExecutable) {
        this.jvmArgs = jvmArgs == null ? DEFAULT_JVM_ARGS : jvmArgs;
        this.killWaitMillis = killWaitMillis;
        this.classPath = classPath;
        this.javaExecutable = javaExecutable;
    }

    /** {@code System.getProperty("java.home") + "/bin/java"}（= Node 的 {@code process.execPath}）。 */
    public static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    @Override
    public Run launch(Path taskDir, String runId, Listener listener) {
        ProcessBuilder builder = new ProcessBuilder(
                command(javaExecutable, classPath, jvmArgs, taskDir, runId));
        applyChildEnvironment(builder);
        try {
            return new Forked(builder.start(), listener, killWaitMillis);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /**
     * 把子进程的环境<b>就地</b>换成 {@link #childEnvironment} 那张白名单（可单测的封装）。
     *
     * <p>⚠ {@code environment.clear()} 一步不能省：{@link ProcessBuilder#environment()}
     * 缺省<b>继承父进程的全部环境</b>，不清就等于把 {@link #CLEARED_KEYS} 那八个模型 Key
     * 一并交给子进程——Node 侧是「显式清空成空串」，这边是「根本不存在」。
     */
    static void applyChildEnvironment(ProcessBuilder builder) {
        Map<String, String> environment = builder.environment();
        Map<String, String> inherited = new LinkedHashMap<>(environment);
        environment.clear();
        environment.putAll(childEnvironment(inherited));
    }

    /**
     * 命令行拼装（<b>纯函数</b>，可逐条对拍）。
     *
     * <p>顺序即契约：{@code <java> <jvmArgs…> -cp <classPath> [-Dloader.main=<主类> <启动器>] <taskDir> <runId>}
     * ——{@code -Dloader.main} 是 <b>JVM 参数</b>，必须排在主类之前；
     * 两个位置参数恒为 {@code <taskDir> <runId>}（{@code VectorQaWorkerMain.run} 就按这个顺序取）。
     */
    static List<String> command(String javaExecutable, String classPath, String jvmArgs,
                                Path taskDir, String runId) {
        List<String> command = new ArrayList<>();
        command.add(javaExecutable);
        command.addAll(splitJvmArgs(jvmArgs));
        command.add("-cp");
        command.add(classPath == null ? "" : classPath);
        if (springBootFatJar(classPath)) {
            command.add(LOADER_MAIN_PROPERTY);
            command.add(PROPERTIES_LAUNCHER_CLASS);
        } else {
            command.add(WORKER_MAIN_CLASS);
        }
        command.add(String.valueOf(taskDir));
        command.add(runId);
        return List.copyOf(command);
    }

    /** {@code jvmArgs} 按空白切；空串与多余空白都吃掉（配置口是单个字符串，不是数组）。 */
    static List<String> splitJvmArgs(String jvmArgs) {
        if (jvmArgs == null || jvmArgs.isBlank()) {
            return List.of();
        }
        return Arrays.stream(jvmArgs.trim().split("\\s+")).filter(arg -> !arg.isEmpty()).toList();
    }

    /**
     * {@code java.class.path} 是不是<b>一个 Spring Boot fat jar</b>。
     *
     * <p>三条同时成立才算：只有一个非空条目、以 {@code .jar} 结尾、且这个 jar 里<b>真有</b>
     * {@value #PROPERTIES_LAUNCHER_ENTRY}。⚠ 第三条不能省：surefire 的
     * {@code surefirebooter*.jar} 也是「单个 jar」，但它里面没有 Spring Boot 的启动器
     * ⇒ 只看条目数会在测试里拼出一条起不来的命令。反过来，真 fat jar 一定含这个条目
     * （它随默认的 {@code JarLauncher} 布局一起打进去，2026-11-11 实测）。
     */
    static boolean springBootFatJar(String classPath) {
        List<String> entries = classPathEntries(classPath);
        if (entries.size() != 1) {
            return false;
        }
        String entry = entries.get(0);
        if (!entry.endsWith(".jar")) {
            return false;
        }
        Path jar = Path.of(entry);
        if (!Files.isRegularFile(jar)) {
            return false;
        }
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            return zip.getEntry(PROPERTIES_LAUNCHER_ENTRY) != null;
        } catch (IOException error) {
            return false;
        }
    }

    static List<String> classPathEntries(String classPath) {
        if (classPath == null) {
            return List.of();
        }
        return Arrays.stream(classPath.split(File.pathSeparator, -1))
                .filter(entry -> !entry.isBlank()).toList();
    }

    /**
     * 子进程的环境：只透传 {@link #PASSTHROUGH_ENV}。
     *
     * <p>⚠ 比 Node 的「{@code {...process.env, ...CLEARED_KEYS}} 把八个 Key 清空成空串」更干净：
     * 这边是<b>根本不存在</b>（{@code System.getenv("LLM_KEY")} 给 {@code null}），
     * 于是「worker 里读到半截 Key」这种状态在 Java 侧无法构造出来。
     */
    static Map<String, String> childEnvironment(Map<String, String> inherited) {
        Map<String, String> environment = new LinkedHashMap<>();
        for (String key : PASSTHROUGH_ENV) {
            String value = inherited.get(key);
            if (value != null) {
                environment.put(key, value);
            }
        }
        return environment;
    }

    /**
     * stdout <b>一行</b>的处置（{@code Forked.pumpMessages} 的纯函数那一半，可单测）。
     *
     * <p>⚠ 两条口径都不许松：解析必须走 {@link Json#parseStrict}（宽松读只吃第一个 JSON 值，
     * 会把 {@code {"type":"done"} 尾巴} 这种半截行<b>当成一条正常消息</b>放过去）；
     * 解析不出的行必须<b>转进 stderr 缓冲</b>——那是「子进程往 stdout 打了日志」这件事
     * 唯一的排障线索，抹掉就再也查不回来。
     */
    static void handleStdoutLine(String line, Listener listener, StderrCapture stderr) {
        if (line.isBlank()) {
            return;
        }
        JsonNode message = tryParse(line);
        if (message == null) {
            stderr.append("[stdout 不是 JSON] " + line + System.lineSeparator());
            return;
        }
        if (listener != null) {
            listener.onMessage(message);
        }
    }

    /** 严格解析一行；解析不出给 {@code null}（调用方据此转 stderr）。 */
    static JsonNode tryParse(String line) {
        try {
            return Json.parseStrict(line);
        } catch (RuntimeException error) {
            return null;
        }
    }

    /** 一次已 fork 的运行：两个 daemon 读线程分别读干 stdout（IPC）与 stderr（前 4096 字符）。 */
    private static final class Forked implements Run {

        private final Process process;
        private final StderrCapture stderr = new StderrCapture();
        private final Thread stdoutReader;
        private final Thread stderrReader;
        private final long killWaitMillis;

        /** 发出去过的信号名（{@code SIGTERM} / {@code SIGKILL}）；没发过就是 {@code null}。 */
        private volatile String sentSignal;

        Forked(Process process, Listener listener, long killWaitMillis) {
            this.process = process;
            this.killWaitMillis = killWaitMillis;
            this.stdoutReader = start("vector-qa-worker-stdout",
                    () -> pumpMessages(process, listener, stderr));
            this.stderrReader = start("vector-qa-worker-stderr", () -> pumpStderr(process, stderr));
        }

        @Override
        public int await() throws InterruptedException {
            int exitCode = process.waitFor();
            stdoutReader.join();
            stderrReader.join();
            return exitCode;
        }

        @Override
        public boolean awaitExited(long millis) throws InterruptedException {
            return process.waitFor(millis, TimeUnit.MILLISECONDS);
        }

        /**
         * {@code close(code, signal)} 的 Java 形态：JVM 拿不到「子进程被哪个信号打死」，
         * 只能记「<b>本进程</b>发过哪个」——正常退出时 {@code sentSignal} 恒为 {@code null}
         * （{@link #terminate()} / {@link #destroy()} 对已退出的进程是空操作，见 {@link #signal}）。
         */
        @Override
        public Exit exit() {
            if (process.isAlive()) {
                return null;
            }
            String signal = sentSignal;
            return signal == null ? Exit.code(process.exitValue()) : Exit.signal(signal);
        }

        @Override
        public void terminate() {
            signal("SIGTERM", false);
        }

        @Override
        public void destroy() {
            signal("SIGKILL", true);
        }

        /** 对已退出的进程发信号是空操作（Node 的 {@code child.kill()} 同口径）。 */
        private void signal(String name, boolean forcible) {
            if (!process.isAlive()) {
                return;
            }
            sentSignal = name;
            if (forcible) {
                process.destroyForcibly();
            } else {
                process.destroy();
            }
        }

        @Override
        public void cancel() {
            terminate();
            try {
                if (!awaitExited(killWaitMillis)) {
                    destroy();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                destroy();
            }
        }

        @Override
        public boolean alive() {
            return process.isAlive();
        }

        @Override
        public String stderrTail() {
            return stderr.text();
        }

        private static Thread start(String name, Runnable body) {
            Thread thread = new Thread(body, name);
            thread.setDaemon(true);
            thread.start();
            return thread;
        }

        /** stdout = IPC 通道：一行一条紧凑 JSON；解析不出的行转进 stderr 缓冲（见类注释第 ③ 条）。 */
        private static void pumpMessages(Process process, Listener listener, StderrCapture stderr) {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    handleStdoutLine(line, listener, stderr);
                }
            } catch (IOException error) {
                stderr.append("[stdout 读取失败] " + error.getMessage() + System.lineSeparator());
            }
        }

        /** stderr 必须<b>读干</b>（否则子进程写满管道缓冲区就阻塞），但只留前 4096 字符。 */
        private static void pumpStderr(Process process, StderrCapture stderr) {
            try (Reader reader = new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8)) {
                char[] buffer = new char[1024];
                int read;
                while ((read = reader.read(buffer)) >= 0) {
                    stderr.append(new String(buffer, 0, read));
                }
            } catch (IOException error) {
                stderr.append("[stderr 读取失败] " + error.getMessage() + System.lineSeparator());
            }
        }
    }

    /**
     * stderr 的前 {@value VectorQaWorkerLauncher#STDERR_CAPTURE_CHARS} 个字符（线程安全）。
     *
     * <p>两个实现共用：fork 版由读线程写、调用方读；进程内版由 {@code PrintStream} 写。
     * ⚠ 超出上限之后<b>照样吞掉</b>而不抛——Node 侧就是这个行为，而且「日志太长把父进程撑爆」
     * 比「日志被截断」严重得多。
     */
    static final class StderrCapture {

        private final StringBuilder buffer = new StringBuilder();

        synchronized void append(String chunk) {
            int room = VectorQaWorkerLauncher.STDERR_CAPTURE_CHARS - buffer.length();
            if (room <= 0) {
                return;
            }
            buffer.append(chunk, 0, Math.min(room, chunk.length()));
        }

        synchronized String text() {
            return buffer.toString();
        }
    }
}

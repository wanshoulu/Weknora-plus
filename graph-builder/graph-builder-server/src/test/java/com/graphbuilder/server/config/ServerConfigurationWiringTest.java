package com.graphbuilder.server.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.embedding.EmbeddingClient;
import com.graphbuilder.core.embedding.EmbeddingRoute;
import com.graphbuilder.core.embedding.EmbeddingService;
import com.graphbuilder.core.extract.GraphExtractor;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.llm.LlmRoute;
import com.graphbuilder.core.llm.RoutedLlmClient;
import com.graphbuilder.core.vectorqa.VectorQaEmbeddingPort;
import com.graphbuilder.core.vectorqa.VectorQaStore;
import com.graphbuilder.server.adapter.ForkedJvmVectorQaWorker;
import com.graphbuilder.server.adapter.GraphExtractorEngineFactory;
import com.graphbuilder.server.service.VectorQaJobRegistry;
import com.graphbuilder.server.service.VectorQaLogSink;
import com.graphbuilder.server.service.VectorQaMaintenance;
import com.graphbuilder.server.service.VectorQaService;
import com.graphbuilder.server.spi.ExtractEngineFactory;
import com.graphbuilder.server.spi.VectorQaWorkerLauncher;
import com.graphbuilder.server.store.DataPaths;
import com.graphbuilder.server.web.HealthController;
import com.graphbuilder.server.web.VectorQaOptionsFilter;
import com.graphbuilder.server.web.VectorQaRouter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 整个 {@link GraphBuilderServerConfiguration} 的装配图能不能**真的解析出来**。
 *
 * <p>本仓的其余测试一律直接 {@code new} 被测对象（沙箱禁 socket，起不了真服务），
 * 于是「Bean 之间的依赖关系」这件事没有任何用例经过——批次 3A-2 之后这里已经栽过一次：
 * 单测全绿，但宿主一启动就 {@code UnsatisfiedDependencyException}。
 *
 * <p>这里用 {@link ApplicationContextRunner}（**非 web** 上下文，一个端口都不绑）把配置类
 * 整体拉起来。{@code @RestController} 在非 web 上下文里只是个普通 Bean，照样会被构造，
 * 所以控制器的构造注入也一并被验到。
 *
 * <p>第二条用例另加 {@link ConfigDataApplicationContextInitializer} 把
 * {@code application.yml} 也读进来，验的是**另一件此前没有任何用例经过的事**：
 * yml 里那层 {@code ${NODE_STYLE_ENV:}} 间接到底通不通（台账 #145）。Spring 的宽松绑定
 * 只认 {@code GRAPH_BUILDER_LLM_PROVIDER_KEYS_DEEPSEEK_KEY} 这种形式，<b>不会</b>自动把
 * {@code DEEPSEEK_KEY} 灌进 Map——全靠 yml 里逐个显式列出，漏一个键就是静默降级。
 *
 * <p>后三条用例钉的是<b>离线 / 私有化部署的接管方式</b>——模型通道一共三个调用点，
 * 少接一个就会出现「大部分模型接口正常、只有一条链路还在打公网」这种极难排查的现场：
 * <ol>
 *   <li>{@link LlmClient}：chat 通道，宿主注册同类型 Bean 即让位（{@code @ConditionalOnMissingBean}）；</li>
 *   <li>{@link GraphExtractor.LlmCall}：{@code POST /extract} 的出网层。只覆盖 ①
 *       <b>覆盖不到</b>它（工厂仍是 {@link GraphExtractorEngineFactory}），但注册这个 Bean
 *       就能把出网那一层换掉，分块 / 续跑 / 去重仍用内置内核；</li>
 *   <li>{@link EmbeddingClient} + {@link EmbeddingRoute} 伪路由：向量化通道，
 *       两者都是可空接缝（{@code ObjectProvider} 收口），注册即接管。</li>
 * </ol>
 * 原本这里还有两条 {@code MODEL_MODE=offline} 的用例，随离线信封模块整体删除。
 *
 * <p><b>第三至第七条用例是批次 V7 / V8d 补的</b>：vector-qa 那一段一共加了 8 个 {@code @Bean}
 * （{@code vectorQaWorkerLauncher} / {@code vectorQaStore} / {@code vectorQaEmbeddingPort}
 * / {@code vectorQaJobRegistry} / {@code vectorQaService} / {@code vectorQaRouter}
 * / {@code vectorQaOptionsFilter} / {@code vectorQaMaintenance}），每一个都是宿主的<b>覆盖点</b>。
 * 此前只有 {@code vectorQaWorkerLauncher} 一个被断言过（第一条用例），其余几个「能不能解析出来」
 * 全凭 {@code mvn test} 里别的类恰好 {@code new} 过一遍——那<b>不</b>经过 Spring 的依赖图。
 * 这里把这几个 Bean 的名字与类型一次钉住，另外把 {@code graph-builder.vector-qa.*}
 * 三个配置键的绑定（含「空串折 {@code null}」那条口径）也钉住。
 */
@DisplayName("GraphBuilderServerConfiguration 的装配图可解析")
class ServerConfigurationWiringTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(GraphBuilderServerConfiguration.class);

    @Test
    @DisplayName("默认属性即可启动：HealthController 构造注入成立，/healthz 没有 models 键")
    void contextLoadsWithDefaults(@TempDir Path dataDir) {
        runner.withPropertyValues("graph-builder.data-dir=" + dataDir)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(HealthController.class);
                    assertThat(context).hasSingleBean(LlmClient.class);
                    // 批次 V6：计算子进程默认 fork JVM（进程内实现只作对拍夹具，不当生产缺省）
                    assertThat(context).hasSingleBean(VectorQaWorkerLauncher.class);
                    assertThat(context.getBean(VectorQaWorkerLauncher.class))
                            .isInstanceOf(ForkedJvmVectorQaWorker.class);
                    assertThat(context.getBean(HealthController.class).health().has("models")).isFalse();
                });
    }

    @Test
    @DisplayName("application.yml 的 ${NODE_STYLE_ENV:} 间接真的通：Node 的环境变量名能被读到")
    void ymlBindsNodeStyleEnvNames(@TempDir Path dataDir) {
        runner.withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("graph-builder.data-dir=" + dataDir,
                        "DEEPSEEK_KEY=sk-probe",
                        "QWEN_EMBEDDING_MODEL=text-embedding-v4-probe",
                        "EMBEDDING_CACHE_MAX_ENTRIES=3000",
                        "CLOSURE_CONTENT_STRICT=warn",
                        "CLOSURE_STRICT_LEAF=warn",
                        "HUGEGRAPH_CLEAN_BATCH=500")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    GraphBuilderProperties.Llm llm =
                            context.getBean(GraphBuilderProperties.class).getLlm();

                    assertThat(llm.getProviderKeys())
                            .containsEntry("DEEPSEEK_KEY", "sk-probe")
                            .containsEntry("QWEN_EMBEDDING_MODEL", "text-embedding-v4-probe");
                    // 没设的键绑成空串，等价于未配置：modelEnv 的 putIfFilled 会整个跳过，
                    // 所以 LlmRoutes 看到的是「这个键不存在」而不是「配了个空 key」
                    assertThat(llm.getProviderKeys()).containsEntry("KIMI_KEY", "");
                    // api-key 没配 ⇒ 走 env 驱动的 RoutedLlmClient，而不是 properties 驱动那条
                    assertThat(context.getBean(LlmClient.class)).isInstanceOf(RoutedLlmClient.class);
                    // ⚠ 同一类坑的第二个实例：EMBEDDING_CACHE_MAX_ENTRIES 也不在 modelEnv 的固定映射里，
                    // 只能靠 provider-keys 直传。漏了它 EmbeddingService 恒用默认 20000 条
                    // （1024 维装箱后约 580MB 常驻堆），小内存机器上一次部署就 OutOfMemoryError
                    assertThat(llm.getProviderKeys()).containsEntry("EMBEDDING_CACHE_MAX_ENTRIES", "3000");
                    assertThat(context.getBean(EmbeddingService.class).memCacheLimit()).isEqualTo(3000);
                    // ⚠ 同一类坑的第三个实例：CLOSURE_CONTENT_STRICT / CLOSURE_STRICT_LEAF 由 core 的
                    // ContentCheck.contentMode / DeployClosure.leafStrictMode 读取，走的是 deployEnv
                    // 那条链（不是 provider-keys）。漏了接线，两个灰度开关恒为默认 fail，
                    // 应急降噪时改环境变量完全无效——而且不会报错，只会「配了没用」。
                    GraphBuilderProperties.Deploy deploy =
                            context.getBean(GraphBuilderProperties.class).getDeploy();
                    assertThat(deploy.getClosureContentStrict()).isEqualTo("warn");
                    assertThat(deploy.getClosureStrictLeaf()).isEqualTo("warn");
                    // HUGEGRAPH_CLEAN_BATCH 同属 deployEnv 那条链：漏接线的话 core 恒用默认 1000，
                    // 而服务端 evaluationTimeout=30s 下单批 1000 会超时整批回滚——同样是「配了没用」
                    assertThat(deploy.getHugegraph().getCleanBatch()).isEqualTo("500");
                });
    }

    /**
     * vector-qa 那一段的<b>七个</b> Bean 与三个配置键（批次 V7，第七个是 V8d 的
     * {@code vectorQaOptionsFilter}）。
     *
     * <p>Bean 名是<b>字面量</b>而不是 {@code @Bean} 方法名的反射：这七个名字就是文档
     * （{@code docs/04-integration-guide.md}）里写给宿主的<b>覆盖点</b>，改名等于改契约，
     * 必须红在这里而不是红在宿主的 {@code @Primary} 装配上。
     */
    @Test
    @DisplayName("vector-qa 七个 Bean 全在装配图里，Bean 名即覆盖点，vector-qa.* 三个键真能绑进来")
    void vectorQaBeansWireAndConfigBinds(@TempDir Path dataDir) {
        Path override = dataDir.resolve("elsewhere").resolve("tasks");
        runner.withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("graph-builder.data-dir=" + dataDir,
                        "graph-builder.vector-qa.data-dir=" + override,
                        "graph-builder.vector-qa.worker.jvm-args=-Xmx64m -Dprobe=1",
                        "graph-builder.vector-qa.worker.kill-wait-millis=1234")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(VectorQaStore.class);
                    assertThat(context).hasSingleBean(VectorQaEmbeddingPort.class);
                    assertThat(context).hasSingleBean(VectorQaJobRegistry.class);
                    assertThat(context).hasSingleBean(VectorQaService.class);
                    assertThat(context).hasSingleBean(VectorQaRouter.class);
                    assertThat(context).hasSingleBean(VectorQaMaintenance.class);
                    assertThat(context).hasSingleBean(VectorQaOptionsFilter.class);
                    // 七个覆盖点的 Bean 名（vectorQaWorkerLauncher 由第一条用例钉实现类型）
                    assertThat(context.getBeanNamesForType(VectorQaStore.class))
                            .containsExactly("vectorQaStore");
                    assertThat(context.getBeanNamesForType(VectorQaEmbeddingPort.class))
                            .containsExactly("vectorQaEmbeddingPort");
                    assertThat(context.getBeanNamesForType(VectorQaJobRegistry.class))
                            .containsExactly("vectorQaJobRegistry");
                    assertThat(context.getBeanNamesForType(VectorQaService.class))
                            .containsExactly("vectorQaService");
                    assertThat(context.getBeanNamesForType(VectorQaRouter.class))
                            .containsExactly("vectorQaRouter");
                    assertThat(context.getBeanNamesForType(VectorQaMaintenance.class))
                            .containsExactly("vectorQaMaintenance");
                    assertThat(context.getBeanNamesForType(VectorQaOptionsFilter.class))
                            .containsExactly("vectorQaOptionsFilter");
                    // 依赖图真的连上了：router → service → registry → store 是同一条链上的同一批实例
                    assertThat(context.getBean(VectorQaRouter.class).service())
                            .isSameAs(context.getBean(VectorQaService.class));
                    assertThat(context.getBean(VectorQaService.class).jobs())
                            .isSameAs(context.getBean(VectorQaJobRegistry.class));
                    assertThat(context.getBean(VectorQaJobRegistry.class).store())
                            .isSameAs(context.getBean(VectorQaStore.class));
                    // V8e（Bug B）：注册表拿到的必须是生产出口 SYSTEM——关停那行日志靠它才落盘。
                    // 换成收集器或换成 System.Logger 的实现，行为全对但日志静默丢失（见 VectorQaLogSinkTest）
                    assertThat(context.getBean(VectorQaJobRegistry.class).logSink())
                            .isSameAs(VectorQaLogSink.SYSTEM);
                    // V8d：OPTIONS 过滤器用的是容器里那一份 router（不是自己抄一份头）
                    assertThat(context.getBean(VectorQaOptionsFilter.class).router())
                            .isSameAs(context.getBean(VectorQaRouter.class));
                    // data-dir 显式给了值 ⇒ 任务根就是它（绝对化 + 归一之后）
                    assertThat(context.getBean(VectorQaStore.class).root())
                            .isEqualTo(override.toAbsolutePath().normalize());
                    // worker 的两个旋钮绑进 properties，并且真的传给了启动器
                    GraphBuilderProperties.VectorQa.Worker worker =
                            context.getBean(GraphBuilderProperties.class).getVectorQa().getWorker();
                    assertThat(worker.getJvmArgs()).isEqualTo("-Xmx64m -Dprobe=1");
                    assertThat(worker.getKillWaitMillis()).isEqualTo(1234L);
                });
    }

    /**
     * {@code data-dir} 的<b>缺省</b>与<b>空串</b>两条口径：yml 里写的是
     * {@code ${VECTOR_QA_DATA_DIR:}}，环境变量没给时绑进来的是<b>空串</b>而不是缺席——
     * {@code setDataDir} 必须把它折成 {@code null}，否则 {@code Paths.get("")} 会把任务根
     * 钉在<b>进程的工作目录</b>上（Node 侧 {@code process.env.X || 缺省} 天然没这个坑）。
     */
    @Test
    @DisplayName("vector-qa.data-dir 缺省与空串都落在 <data-dir>/vector-qa/tasks")
    void vectorQaDataDirFallsBackUnderDataDir(@TempDir Path dataDir) {
        Path expected = dataDir.resolve("vector-qa").resolve("tasks").toAbsolutePath().normalize();
        runner.withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("graph-builder.data-dir=" + dataDir,
                        "VECTOR_QA_DATA_DIR=")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(GraphBuilderProperties.class)
                            .getVectorQa().getDataDir())
                            .as("空串折成 null")
                            .isNull();
                    assertThat(context.getBean(VectorQaStore.class).root()).isEqualTo(expected);
                    // worker 的两个旋钮回到缺省值
                    GraphBuilderProperties.VectorQa.Worker worker =
                            context.getBean(GraphBuilderProperties.class).getVectorQa().getWorker();
                    assertThat(worker.getJvmArgs()).isEqualTo("-Xshare:auto -XX:TieredStopAtLevel=1");
                    assertThat(worker.getKillWaitMillis()).isEqualTo(5000L);
                });
    }

    /**
     * {@code V8-G03}：{@code DataPaths.vectorQaTasksDir()} 尾巴上那个 {@code .normalize()}。
     *
     * <p>⚠ <b>必须绕开容器直接构造 {@code DataPaths}</b>——这是本轮实测出来的一条：Spring Boot 的
     * binder 在把 {@code String} 绑成 {@code Path} 时<b>自己就已经归一过了</b>
     * （{@code /a/elsewhere/../nested} 绑进来就是 {@code /a/nested}；用 {@code Binder} +
     * {@code MapConfigurationPropertySource} 单独跑过一遍实证），于是走
     * {@code ApplicationContextRunner} 的那条路<b>永远照不到</b> {@code DataPaths} 自己那个
     * {@code .normalize()}——第一版就是这么写的，{@code V8-G03} 照样 GREEN。
     *
     * <p>那这个 {@code normalize()} 是不是白写的？<b>不是</b>：形态 B（{@code @Import} 并入平台）
     * 下宿主完全可能用 Java 代码直接 {@code setDataDir(Paths.get("a/../b"))} 绕开 binder
     * ⇒ 归一仍然是 {@code DataPaths} 自己的责任，照抄不删。
     */
    @Test
    @DisplayName("vectorQaTasksDir 自己归一 .. 段（binder 已经归过一次，形态 B 直接调 setter 时靠它）")
    void vectorQaDataDirIsNormalized(@TempDir Path dataDir) {
        GraphBuilderProperties properties = new GraphBuilderProperties();
        properties.setDataDir(dataDir);
        properties.getVectorQa()
                .setDataDir(dataDir.resolve("elsewhere").resolve("..").resolve("nested"));
        assertThat(new DataPaths(properties).vectorQaTasksDir())
                .as("override 那一支：`..` 段被归一掉")
                .isEqualTo(dataDir.resolve("nested").toAbsolutePath().normalize());

        GraphBuilderProperties fallback = new GraphBuilderProperties();
        fallback.setDataDir(dataDir.resolve("elsewhere").resolve(".."));
        assertThat(new DataPaths(fallback).vectorQaTasksDir())
                .as("缺省那一支：<data-dir>/vector-qa/tasks 同样归一")
                .isEqualTo(dataDir.resolve("vector-qa").resolve("tasks").toAbsolutePath().normalize());
    }

    /**
     * {@code V8-G05} / {@code V8-G06}：两个 worker 旋钮的 **Java 字段缺省值**。
     *
     * <p>既有用例断言到的那份字面量其实来自 {@code application.yml}
     * （{@code ${VECTOR_QA_WORKER_JVM_ARGS:-Xshare:auto -XX:TieredStopAtLevel=1}}）——
     * yml 的缺省**盖住了**字段初始化值，所以改字段不会红。而**形态 B（{@code @Import} 并入平台）**
     * 加载的是宿主自己的 yml，{@code graph-builder.vector-qa.*} 很可能整个缺席 ⇒ 那时生效的
     * 就是字段缺省值。⚠ 期望值按 V6 立的**字面量纪律**写字面量、不引被测常量。
     */
    @Test
    @DisplayName("vector-qa 的两个 worker 旋钮：Java 字段缺省值本身也要钉（形态 B 不加载本仓 yml 时靠它）")
    void vectorQaWorkerDefaultsLiveInJavaToo() {
        GraphBuilderProperties.VectorQa.Worker worker =
                new GraphBuilderProperties().getVectorQa().getWorker();
        assertThat(worker.getJvmArgs()).isEqualTo("-Xshare:auto -XX:TieredStopAtLevel=1");
        assertThat(worker.getKillWaitMillis()).isEqualTo(5000L);
        assertThat(new GraphBuilderProperties().getVectorQa().getDataDir())
                .as("字段缺省是 null ⇒ 任务根落在 <data-dir>/vector-qa/tasks")
                .isNull();
    }

    /**
     * {@code V8-G07} / {@code V8-G09}（顺带把 {@code V8-T02} 的观测点也补上）：
     * ① 两个旋钮**真的传进了**启动器 Bean（既有用例只断到 properties 那一层，
     * 于是「Bean 里写死一组常量」也照样绿）；② {@code @Bean(initMethod = "start")} **真的跑过**
     * ——既有用例只断「Bean 在」，把 {@code initMethod} 整个去掉也照样绿，
     * 而 {@code scheduled()} 正是「每小时的 prune 定时器装了没有」那个面。
     *
     * <p>批次 V8b 又给这一例加了一个面：{@code initMethod} 那次 {@code start()} 还必须把
     * <b>关停 hook</b> 挂上 JVM（{@code shutdownHook()} 非空 + 线程名钉死），
     * 否则「父死子亡」的父进程那一半在真机上就是空的——而这件事
     * {@code VectorQaMaintenanceTest} 只能证明「直接 new 的时候装了」，证明不了「Spring 真调了 start()」。
     */
    @Test
    @DisplayName("两个旋钮真的传进启动器 Bean；maintenance 的 initMethod 真的跑过（定时器已装）")
    void vectorQaWorkerKnobsReachTheLauncherAndMaintenanceStarts(@TempDir Path dataDir) {
        runner.withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("graph-builder.data-dir=" + dataDir,
                        "graph-builder.vector-qa.worker.jvm-args=-Xmx64m -Dprobe=1",
                        "graph-builder.vector-qa.worker.kill-wait-millis=1234")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    VectorQaWorkerLauncher launcher = context.getBean(VectorQaWorkerLauncher.class);
                    assertThat(launcher).isInstanceOf(ForkedJvmVectorQaWorker.class);
                    assertThat(launcher)
                            .as("两个旋钮逐字传进构造器，而不是走字段缺省")
                            .extracting("jvmArgs", "killWaitMillis")
                            .containsExactly("-Xmx64m -Dprobe=1", 1234L);
                    VectorQaMaintenance maintenance = context.getBean(VectorQaMaintenance.class);
                    try {
                        assertThat(maintenance.scheduled())
                                .as("initMethod=\"start\" 跑过 ⇒ 每小时的 prune 定时器已装")
                                .isTrue();
                        // V8b：initMethod 那一次 start() 还得把关停 hook 真的挂上 JVM
                        // （§4.4「父死子亡」的父进程那一半）；名字写字面量，不引被测常量
                        assertThat(maintenance.shutdownHook())
                                .as("initMethod=\"start\" 跑过 ⇒ 关停 hook 已装")
                                .isNotNull();
                        assertThat(maintenance.shutdownHook().getName()).isEqualTo("vector-qa-shutdown");
                    } finally {
                        maintenance.stop();
                    }
                    assertThat(maintenance.shutdownHook())
                            .as("destroyMethod=\"stop\" 之前 hook 已摘（stop() 自己也会摘，这里钉的是可摘性）")
                            .isNull();
                });
    }

    @Test
    @DisplayName("宿主覆盖 LlmClient 即接管问答链路；/extract 的出网层要另注册 LlmCall")
    void hostLlmClientBeanOverridesOnlyTheChatCallPoint(@TempDir Path dataDir) {
        runner.withPropertyValues("graph-builder.data-dir=" + dataDir)
                .withBean(LlmClient.class, StubLlm::new)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(LlmClient.class)).isInstanceOf(StubLlm.class);
                    assertThat(context.getBean(LlmClient.class).chat("p", "s", LlmClient.Options.defaults()))
                            .isEqualTo("stub");
                    // ⚠ 覆盖 LlmClient 覆盖不到 POST /api/org-graph/extract：这一面必须单独接管
                    // （下一条用例钉的就是「注册 LlmCall Bean 即接管出网层」）
                    assertThat(context.getBean(ExtractEngineFactory.class))
                            .isInstanceOf(GraphExtractorEngineFactory.class);
                });
    }

    @Test
    @DisplayName("宿主注册 GraphExtractor.LlmCall 即接管 /extract 的出网层，内核仍是内置的")
    void hostLlmCallBeanTakesOverTheExtractChannel(@TempDir Path dataDir) {
        StubLlmCall llmCall = new StubLlmCall();
        runner.withPropertyValues("graph-builder.data-dir=" + dataDir)
                .withBean(GraphExtractor.LlmCall.class, () -> llmCall)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ExtractEngineFactory factory = context.getBean(ExtractEngineFactory.class);
                    assertThat(factory).isInstanceOf(GraphExtractorEngineFactory.class);

                    ObjectNode result = factory.create(extractOptions())
                            .extractFromDocsResumable(List.of(chunk()), resumableOptions());

                    // 出网那一层落在宿主注入的 LlmCall 上，而不是内置的 RoutedExtractorLlm
                    assertThat(llmCall.prompts).hasSize(1);
                    assertThat(result.get("failedDocs")).isEmpty();
                    assertThat(result.get("entities")).isEmpty();
                });
    }

    @Test
    @DisplayName("宿主注册 EmbeddingClient + 伪 EmbeddingRoute 即接管向量化，内置 HTTP 传输让位")
    void hostEmbeddingBeansTakeOverVectorization(@TempDir Path dataDir) {
        StubEmbeddingClient client = new StubEmbeddingClient();
        runner.withPropertyValues("graph-builder.data-dir=" + dataDir)
                .withBean(EmbeddingClient.class, () -> client)
                .withBean(EmbeddingRoute.class, ServerConfigurationWiringTest::offlineRoute)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    EmbeddingService service = context.getBean(EmbeddingService.class);
                    // 伪路由生效：apiKey 非空 ⇒ available()，model / dim / provider 全是离线那份
                    assertThat(service.currentRoute()).isEqualTo(offlineRoute());
                    assertThat(service.embeddingStatus().get("model").asText())
                            .isEqualTo("offline-embedding");

                    // cache=off ⇒ 不读不写磁盘缓存，这一跑既不碰文件系统也不开 socket
                    ArrayNode vectors = service.embedTexts(List.of("张三 负责 风控"),
                            new EmbeddingService.Options("off", null, null));

                    assertThat(client.batches).containsExactly(List.of("张三 负责 风控"));
                    assertThat(vectors).hasSize(1);
                    assertThat(vectors.get(0)).hasSize(2);
                });
    }

    /** 离线通道的伪路由：{@code apiStyle} 留 null ⇒ 走 {@code data[].index} 方言。 */
    private static EmbeddingRoute offlineRoute() {
        return new EmbeddingRoute("offline", "offline", "/spi", "offline-embedding", "offline-key",
                "gateway", 2d, null, 10d, null);
    }

    /** {@code ExtractService} 交给工厂的那份 options：键序 {@code llmRoute, entityTypes, …}。 */
    private static ObjectNode extractOptions() {
        ObjectNode options = Json.obj();
        ObjectNode route = options.putObject("llmRoute");
        route.put("host", "offline");
        route.put("path", "/spi");
        route.put("apiKey", "offline-key");
        route.put("model", "offline-chat");
        route.put("provider", "gateway");
        options.put("rootTitle", "根");
        return options;
    }

    /** 一个分块；{@code gleaning=false} + {@code concurrency=1} ⇒ 只调一次模型、不退避重试。 */
    private static JsonNode chunk() {
        ObjectNode doc = Json.obj();
        doc.put("id", "a.md#chunk1");
        doc.put("title", "a.md 第1段");
        doc.put("content", "张三负责风控。");
        return doc;
    }

    private static GraphExtractor.ResumableOptions resumableOptions() {
        return GraphExtractor.ResumableOptions.from(Json.read("{\"gleaning\":false,\"concurrency\":1}"));
    }

    /** 只为验证「装配让位」这件事，不做任何出网。 */
    private static final class StubLlm implements LlmClient {

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public LlmRoute route() {
            return null;
        }

        @Override
        public String chat(String prompt, String system, Options options) {
            return "stub";
        }
    }

    /** 抽取链路的出网层替身：返回一份「零实体零关系」的合法产物，只记下被调了几次。 */
    private static final class StubLlmCall implements GraphExtractor.LlmCall {

        private final List<String> prompts = new ArrayList<>();

        @Override
        public String call(String prompt, String systemPrompt) {
            prompts.add(prompt);
            return "{\"entities\":[],\"relations\":[]}";
        }
    }

    /**
     * 向量化传输替身：按 {@code EmbeddingService.buildBody} 的产物取出文本，
     * 回一份归一化成 {@code data[].index} 方言的响应——这正是对接方要做的全部工作。
     */
    private static final class StubEmbeddingClient implements EmbeddingClient {

        private final List<List<String>> batches = new ArrayList<>();

        @Override
        public JsonNode postJson(EmbeddingRoute route, JsonNode body, long timeoutMillis) {
            List<String> texts = new ArrayList<>();
            body.get("input").forEach(item -> texts.add(item.asText()));
            batches.add(texts);
            ObjectNode response = Json.obj();
            ArrayNode data = response.putArray("data");
            for (int index = 0; index < texts.size(); index++) {
                ObjectNode row = data.addObject();
                Json.putNumber(row, "index", index);
                ArrayNode vector = row.putArray("embedding");
                for (int dimension = 0; dimension < (int) route.dim(); dimension++) {
                    vector.add(0.5d);
                }
            }
            return response;
        }
    }
}

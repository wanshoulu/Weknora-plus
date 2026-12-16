package com.graphbuilder.server.config;

import com.graphbuilder.core.backend.GraphBackends;
import com.graphbuilder.core.deploy.GraphDeployer;
import com.graphbuilder.core.embedding.EmbeddingClient;
import com.graphbuilder.core.embedding.EmbeddingRoute;
import com.graphbuilder.core.embedding.EmbeddingService;
import com.graphbuilder.core.embedding.HttpEmbeddingClient;
import com.graphbuilder.core.extract.GraphExtractor;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.llm.RoutedLlmClient;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.vector.VectorStores;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.vectorqa.VectorQaEmbeddingAdapter;
import com.graphbuilder.core.vectorqa.VectorQaEmbeddingPort;
import com.graphbuilder.core.vectorqa.VectorQaStore;
import com.graphbuilder.server.adapter.BuiltinTemplateLibrary;
import com.graphbuilder.server.adapter.GraphExtractorEngineFactory;
import com.graphbuilder.server.adapter.JdkHttpTransport;
import com.graphbuilder.server.adapter.OpenAiCompatibleLlmClient;
import com.graphbuilder.server.adapter.ForkedJvmVectorQaWorker;
import com.graphbuilder.server.adapter.SimpleXlsxWriter;
import com.graphbuilder.server.service.DeployOrchestrator;
import com.graphbuilder.server.service.DeployTargets;
import com.graphbuilder.server.service.ServerBaselineReader;
import com.graphbuilder.server.service.SshTunnels;
import com.graphbuilder.server.service.VectorQaJobRegistry;
import com.graphbuilder.server.service.VectorQaLogSink;
import com.graphbuilder.server.service.VectorQaMaintenance;
import com.graphbuilder.server.service.VectorQaService;
import com.graphbuilder.server.spi.DocumentTextExtractor;
import com.graphbuilder.server.spi.DocumentTextExtractors;
import com.graphbuilder.server.spi.ExtractEngineFactory;
import com.graphbuilder.server.spi.SshTunnelTransport;
import com.graphbuilder.server.spi.VectorQaWorkerLauncher;
import com.graphbuilder.server.spi.WorkbookReader;
import com.graphbuilder.server.spi.XlsxWriter;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.store.DataPaths;
import com.graphbuilder.server.web.BodyLimitFilter;
import com.graphbuilder.server.web.RequestLogFilter;
import com.graphbuilder.server.web.ServiceTokenFilter;
import com.graphbuilder.server.web.VectorQaController;
import com.graphbuilder.server.web.VectorQaOptionsFilter;
import com.graphbuilder.server.web.VectorQaRouter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * graph-builder 服务装配。
 *
 * <p>宿主平台集成时只需 {@code @Import(GraphBuilderServerConfiguration.class)}：
 * 本配置只声明 {@code com.graphbuilder.server} 下的组件，不干扰宿主自身的扫描路径。
 * 已存在的 {@link LlmClient} Bean 会覆盖默认实现（{@code @ConditionalOnMissingBean}），
 * 便于平台复用自己的模型网关。
 *
 * <p><b>模型通道的四个接缝</b>：离线 / 私有接口只实现这几个已有接口，内核（{@code core}）一行不改。
 * <ul>
 *   <li>{@link LlmClient} —— chat 通道：{@code /fill-gaps} / {@code /audit}
 *       / {@code /node-review} / {@code /audit-stream} / 文档解析全部走它；</li>
 *   <li>{@link GraphExtractor.LlmCall} —— {@code POST /extract} 的<b>第二个调用点</b>，
 *       缺席即回落公网 {@code RoutedExtractorLlm}（内网表现为「只有建图失败、其它模型接口正常」）；</li>
 *   <li>{@link EmbeddingClient} —— 向量化传输，返回体归一化成
 *       {@code {"data":[{"index":i,"embedding":[…]}]}} 即可复用缓存 / 分批 / 进度 / 重试；</li>
 *   <li>{@link EmbeddingRoute} —— 伪路由（可空）：{@code apiKey} 非空是「有没有向量模型」的判据，
 *       {@code model} 进磁盘缓存键，{@code dim} 进 {@code embeddingStatus()} 与建索引。</li>
 * </ul>
 *
 * <p>内置实现一律 {@code @ConditionalOnMissingBean} + {@code @Order(}{@link #BUILTIN_MODEL_ORDER}{@code )}，
 * 离线实现建议 {@code @Order(100)}。⚠ 两个注解各管一件事，别互相指望：{@code @Order} 只在
 * <b>集合口径</b>（{@code ObjectProvider.orderedStream()}，即上面两个可空接缝）下决定胜负；
 * {@link LlmClient} / {@link EmbeddingClient} / {@link ExtractEngineFactory} 是<b>单 Bean 口径</b>，
 * 让位靠 {@code @ConditionalOnMissingBean}——两个同类型 Bean 并存会
 * {@code NoUniqueBeanDefinitionException}。另外 {@code @ConditionalOnBean} 在本类（{@code @Import}
 * 进来的普通 {@code @Configuration}，不是 auto-configuration）里判的是「<b>此刻</b>是否已注册
 * Bean 定义」，宿主把离线实现放在更晚处理的配置里就会静默回落公网，因此这里刻意不用它。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GraphBuilderProperties.class)
@ComponentScan(basePackages = "com.graphbuilder.server")
public class GraphBuilderServerConfiguration {

    /** 内置模型通道的装配优先级（值越小越优先）；离线 / 宿主实现建议 {@code @Order(100)}。 */
    static final int BUILTIN_MODEL_ORDER = 400;

    @Bean
    @ConditionalOnMissingBean
    public DataPaths dataPaths(GraphBuilderProperties properties) {
        return new DataPaths(properties);
    }

    /**
     * jar 内置模板库的启动期播种器（把内置模板补进数据目录，绝不覆盖已有文件）。
     * 宿主要完全自己管模板库时，注册同类型 Bean 顶掉即可（例如一个什么都不做的实现）。
     */
    @Bean
    @ConditionalOnMissingBean
    public BuiltinTemplateLibrary builtinTemplateLibrary() {
        return new BuiltinTemplateLibrary();
    }

    @Bean
    @ConditionalOnMissingBean
    public AssetRegistryStore assetRegistryStore(DataPaths paths) {
        return new AssetRegistryStore(paths);
    }

    @Bean
    @ConditionalOnMissingBean
    public AssetStore assetStore(DataPaths paths, GraphBuilderProperties properties) {
        return new AssetStore(paths, properties);
    }

    /**
     * LLM 客户端。两条实现按「宿主有没有用 properties 钉死路由」二选一：
     * <ul>
     *   <li>{@code graph-builder.llm.api-key} 非空 → {@code OpenAiCompatibleLlmClient}
     *       （properties 驱动，宿主平台复用自己的模型网关时用这条）；</li>
     *   <li>否则 → {@link RoutedLlmClient}（env 驱动，逐字对齐 {@code tools/llm-client.js}：
     *       公网内置路由表回退链、自定义网关 {@code LLM_*} 三件套）。</li>
     * </ul>
     * 两者在「没配任何密钥」时都是 {@code available() == false}，所以对宿主是可替换的。
     *
     * <p><b>离线 / 私有接口怎么接</b>：注册自己的 {@link LlmClient} Bean 即可整体接管
     * （本方法 {@code @ConditionalOnMissingBean} 让位），不要改上面两个实现。实现方必须给出
     * <b>非 null 且 {@code apiKey} 非空</b>的伪 {@link com.graphbuilder.core.llm.LlmRoute}：
     * 四处「有没有模型」的门禁（{@code GraphToolsService} /
     * {@code DocumentParseService} / {@code QualityPipelineService} / {@code ExtractService}）
     * 都读 {@code route() != null}，给 null 的后果是 {@code /audit} 静默 fail-open、
     * {@code /fill-gaps} 恒 503。
     * ⚠ 这个 Bean <b>覆盖不到 {@code POST /extract}</b>，那一面见 {@link #extractEngineFactory}。
     */
    @Bean
    @Order(BUILTIN_MODEL_ORDER)
    @ConditionalOnMissingBean
    public LlmClient llmClient(GraphBuilderProperties properties, HttpTransport transport) {
        String apiKey = properties.getLlm().getApiKey();
        if (apiKey != null && !apiKey.trim().isEmpty()) {
            return new OpenAiCompatibleLlmClient(properties.getLlm());
        }
        return new RoutedLlmClient(modelEnv(properties), transport);
    }

    /**
     * 分块抽取引擎（批次 3D-3，{@code POST /api/org-graph/extract} 的 LLM 通道）。
     *
     * <p>默认实现见 {@link GraphExtractorEngineFactory}：{@code new GraphExtractor(options, routedLlm)}，
     * 出网那一层与 {@link #llmClient} 共用同一个 {@link HttpTransport} ⇒ <b>零新增依赖</b>。
     * {@code env} 走 {@link #modelEnv}。⚠ 这条链路与 {@link #llmClient} 是<b>两个调用点</b>：
     * 私有化部署接管模型通道时必须两者同源，否则会出现「{@code /fill-gaps} 走私有接口、
     * {@code /extract} 还在打公网」——这就是下面那个 {@link GraphExtractor.LlmCall} 接缝存在的理由。
     *
     * <p>之所以做成 Bean 而不是让 {@code ExtractService} 自己 {@code new}：
     * {@code modelEnv(properties)} 是本类的 {@code private static}，翻译「Spring 配置 → env 视图」
     * 的逻辑只此一份。宿主若已有平台侧统一抽取网关，声明同类型 Bean 即整体替换
     * （与 {@code DocumentTextExtractor} / {@code SshTunnelTransport} 同一个套路）。
     *
     * <p><b>离线 / 私有接口怎么接</b>（二选一，都不用改内核）：
     * <ul>
     *   <li>只想换<b>出网那一层</b>（分块 / 续跑 / 去重仍用内置 {@code GraphExtractor}）：注册一个
     *       {@link GraphExtractor.LlmCall} Bean（单方法 {@code call(prompt, systemPrompt)}），
     *       默认实现自动让位；多个时按 {@code @Order} 取最小（建议 100）。⚠ 必须与
     *       {@link #llmClient} <b>同源</b>，否则两条链路分属两个通道；</li>
     *   <li>要换<b>整个抽取引擎</b>：注册 {@link ExtractEngineFactory} Bean 整体替换。</li>
     * </ul>
     */
    @Bean
    @Order(BUILTIN_MODEL_ORDER)
    @ConditionalOnMissingBean
    public ExtractEngineFactory extractEngineFactory(HttpTransport transport,
                                                     GraphBuilderProperties properties,
                                                     ObjectProvider<GraphExtractor.LlmCall> llmCalls) {
        return new GraphExtractorEngineFactory(modelEnv(properties), transport,
                llmCalls.orderedStream().findFirst().orElse(null));
    }


    /**
     * 出站 HTTP 传输。{@code core} 零 HTTP 依赖，Milvus / HugeGraph / embedding 三条外呼链路
     * 都只认这个接口；宿主若已有统一的网络出口（平台侧 HTTP 客户端、带 mTLS 的网关代理），
     * 声明同类型 Bean 即整体替换。
     */
    @Bean
    @ConditionalOnMissingBean
    public HttpTransport httpTransport() {
        return new JdkHttpTransport();
    }

    @Bean
    @ConditionalOnMissingBean
    public XlsxWriter xlsxWriter() {
        return new SimpleXlsxWriter();
    }

    /**
     * 文档二进制解码适配器集合。用 {@code ObjectProvider} 收口而不是直接注入
     * {@code List<DocumentTextExtractor>}：Spring 对集合型构造参数在<b>零候选</b>时会抛
     * {@code NoSuchBeanDefinitionException}，而 docx/pdf 解析是可选能力——宿主没提供
     * POI/PDFBox 时服务仍要能起来（二进制通道退化成 501，文本通道照常）。
     */
    @Bean
    @ConditionalOnMissingBean
    public DocumentTextExtractors documentTextExtractors(ObjectProvider<DocumentTextExtractor> extractors) {
        return new DocumentTextExtractors(extractors.orderedStream().toList());
    }

    /**
     * 内网服务令牌校验。未配置 GRAPH_BUILDER_SERVICE_TOKEN 时过滤器自行短路，
     * 因此独立部署（含自带前端）的行为完全不变。顺序排在访问日志之后、
     * 请求体限制之前，401 也会被 RequestLogFilter 记到。
     */
    @Bean
    @ConditionalOnMissingBean
    @Order(Ordered.HIGHEST_PRECEDENCE + 10)
    public ServiceTokenFilter serviceTokenFilter(GraphBuilderProperties properties) {
        return new ServiceTokenFilter(properties);
    }

    @Bean
    @ConditionalOnMissingBean
    public BodyLimitFilter bodyLimitFilter(GraphBuilderProperties properties) {
        return new BodyLimitFilter(properties);
    }

    /**
     * 访问日志 + {@code X-Request-Id}。放在最外层，于是连 {@link BodyLimitFilter} 的 413
     * 与后续所有分支都能被记到，且 {@code durationMs} 覆盖整条链路。
     */
    @Bean
    @ConditionalOnMissingBean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public RequestLogFilter requestLogFilter(GraphBuilderProperties properties) {
        // 先桥接级别再建过滤器：过滤器的 initFilterBean() 会把生效级别打进「日志配置生效」那行
        AppLog.installLevel(properties.getLogLevel());
        return new RequestLogFilter(properties);
    }

    // ── 部署链路（批次 2C-2c）──

    /** 部署目标解析（{@code targetFromEnv} / {@code availableTargets} / {@code deployTargetsInfo}）。 */
    @Bean
    @ConditionalOnMissingBean
    public DeployTargets deployTargets(GraphBuilderProperties properties) {
        return new DeployTargets(properties.getDeploy());
    }

    /**
     * 三条 SSH 隧道的单例管理。传输层用 {@code ObjectProvider} 收口而不是直接注入：
     * {@code sshd-core} 是 {@code <optional>} 依赖，宿主没引时 {@link SshTunnelConfiguration}
     * 整体退避、零候选，而隧道只是「没配直连 URL 时」的兜底能力——服务仍要能起来。
     * 理由与上面的 {@link DocumentTextExtractors} 完全一致。
     */
    @Bean
    @ConditionalOnMissingBean
    public SshTunnels sshTunnels(GraphBuilderProperties properties,
                                 ObjectProvider<SshTunnelTransport> transport) {
        return new SshTunnels(properties.getDeploy(), transport.getIfAvailable());
    }

    /**
     * 向量化传输。内置实现是 {@link HttpEmbeddingClient}（百炼原生 {@code input.texts} 方言 +
     * OpenAI compatible-mode）。
     *
     * <p><b>离线 / 私有接口怎么接</b>：注册同类型 Bean 即整体替换。契约只有三条：
     * ① 请求体是 {@code EmbeddingService.buildBody} 的产物（{@code model} + {@code input}
     * 裸数组或 {@code input.texts} 包装，按伪路由的 {@code apiStyle} 取用）；
     * ② 返回体归一化成 {@code {"data":[{"index":i,"embedding":[…]}]}}，条数与顺序严格等于输入；
     * ③ {@code 向量化服务返回 <status>} 等四条前端依赖的失败文案由实现方产出
     * （见 {@link EmbeddingClient} 的类注释）。缓存 / 分批 / 减半重试 / 进度回调一行都不用改。
     */
    @Bean
    @Order(BUILTIN_MODEL_ORDER)
    @ConditionalOnMissingBean
    public EmbeddingClient embeddingClient(HttpTransport transport) {
        return new HttpEmbeddingClient(transport);
    }

    /**
     * 向量化服务。{@code core} 只认 {@code Map<String,String>} 形态的环境变量视图，
     * 这里把 Spring 配置翻译回去（键名就是 Node 的环境变量名），避免 {@code core} 反向依赖 Spring。
     *
     * <p>第三个参数是传输级实现（{@link #embeddingClient}），第四个是<b>外部通道钩子路由</b>：
     * 内置公网形态没有这个 Bean，缺席即 null，{@code EmbeddingRoutes.resolve} 照旧回落
     * SiliconFlow。离线部署注册一个 {@link EmbeddingRoute} Bean 给出伪路由即可——
     * {@code apiKey} 必须非空（否则 {@code embedTexts} 抛「未配置语义向量模型（QWEN_KEY）」），
     * {@code apiStyle} 留 null 走 {@code data[].index} 方言，{@code dim} / {@code batchSize}
     * 按离线模型的真实值填。⚠ 显式设 {@code INTENT_EMBEDDING_ROUTE} 仍压过伪路由。
     */
    @Bean(destroyMethod = "shutdown")
    @ConditionalOnMissingBean
    public EmbeddingService embeddingService(DataPaths paths, GraphBuilderProperties properties,
                                             ObjectProvider<EmbeddingClient> clients,
                                             ObjectProvider<EmbeddingRoute> hookRoutes) {
        EmbeddingClient client = clients.orderedStream().findFirst().orElseThrow(
                () -> new IllegalStateException("缺少 EmbeddingClient Bean（内置默认是 HttpEmbeddingClient）"));
        return new EmbeddingService(paths.dataDir().resolve("embeddings-cache.json"),
                modelEnv(properties),
                client,
                hookRoutes.orderedStream().findFirst().orElse(null));
    }

    @Bean
    @ConditionalOnMissingBean
    public GraphBackends graphBackends(HttpTransport transport, GraphBuilderProperties properties,
                                       EmbeddingService embeddingService) {
        return new GraphBackends(transport, deployEnv(properties), System::currentTimeMillis, null,
                embeddingService);
    }

    @Bean
    @ConditionalOnMissingBean
    public VectorStores vectorStores(HttpTransport transport, GraphBuilderProperties properties) {
        return new VectorStores(transport, deployEnv(properties), System::currentTimeMillis, null);
    }

    /** 部署编排（素材向量化一次 → 多目标依次导入），{@code POST /deploy-graph} 的实际执行体。 */
    @Bean
    @ConditionalOnMissingBean
    public GraphDeployer graphDeployer(DataPaths paths, GraphBackends backends, VectorStores vectorStores,
                                       EmbeddingService embeddingService) {
        return new GraphDeployer(paths.dataDir(), backends, vectorStores,
                (texts, progressListener) -> embeddingService.embedTexts(texts,
                        EmbeddingService.Options.of(progressListener)),
                embeddingService::flushDiskCache);
    }

    /**
     * 编排接缝：路由层只认 {@link DeployOrchestrator}，生产实现是 {@link GraphDeployer} 的方法引用。
     * 单独一个 Bean 是为了让宿主（以及进度状态机的对拍测试）能整体替换掉「真的写库」那一步。
     */
    @Bean
    @ConditionalOnMissingBean
    public DeployOrchestrator deployOrchestrator(GraphDeployer deployer) {
        // 两个重载都得转发：只给方法引用会丢掉 refreshTargetUri（隧道地址刷新）那条通道
        return new DeployOrchestrator() {
            @Override
            public ObjectNode deployGraph(JsonNode opts, Consumer<ObjectNode> onProgress) {
                return deployer.deployGraph(opts, onProgress);
            }

            @Override
            public ObjectNode deployGraph(JsonNode opts, Consumer<ObjectNode> onProgress,
                                          GraphDeployer.TargetUriRefresher refreshTargetUri) {
                return deployer.deployGraph(opts, onProgress, refreshTargetUri);
            }
        };
    }

    /**
     * 增量基线回读（{@code readServerBaseline}）：{@code hg-remote} 走 HugeGraph REST，
     * {@code remote} 走 Neo4j 的 HTTP tx 端点（批次 2C-2b-2b）。
     */
    @Bean
    @ConditionalOnMissingBean
    public ServerBaselineReader serverBaselineReader(GraphBuilderProperties properties, DeployTargets targets,
                                                     SshTunnels tunnels, HttpTransport transport) {
        return ServerBaselineReader.withTransport(properties.getDeploy(), targets, tunnels, transport);
    }

    /**
     * vector-qa 计算子进程的启动器（批次 V6）：默认 {@link ForkedJvmVectorQaWorker}。
     *
     * <p>只有 fork 能让「计算过程不调模型」成为<b>结构性保证</b>（子进程的环境里
     * 那八个模型 Key 根本不存在），也只有它有 SIGKILL 兜底 ⇒ 生产一律走这一支。
     * Bean 名 {@code vectorQaWorkerLauncher} 是宿主的<b>覆盖点</b>：容器里不让 fork 的部署
     * （只读文件系统、镜像里没有 {@code java} 可执行文件、seccomp 禁 {@code clone}）
     * 可以换成 {@code com.graphbuilder.server.adapter.InProcessVectorQaWorker}，
     * 两处退化的代价写在它的类注释里。
     */
    @Bean
    @ConditionalOnMissingBean
    public VectorQaWorkerLauncher vectorQaWorkerLauncher(GraphBuilderProperties properties) {
        GraphBuilderProperties.VectorQa.Worker worker = properties.getVectorQa().getWorker();
        return new ForkedJvmVectorQaWorker(worker.getJvmArgs(), worker.getKillWaitMillis());
    }

    /**
     * 向量质检的任务存储（批次 V7）：根目录来自 {@link DataPaths#vectorQaTasksDir()}，
     * 对位 Node 的 {@code process.env.VECTOR_QA_DATA_DIR || <repo>/data/vector-qa/tasks}。
     *
     * <p>用<b>系统时钟与系统随机源</b>的那个构造器：golden 对拍另建钉死时钟的 store
     * （{@code VectorQaGolden.tickingStore}），生产侧不能钉。
     */
    @Bean
    @ConditionalOnMissingBean
    public VectorQaStore vectorQaStore(DataPaths paths) {
        return new VectorQaStore(paths.vectorQaTasksDir());
    }

    /**
     * 向量化端口（批次 V7）：薄适配到既有的 {@link EmbeddingService}。
     *
     * <p>Bean 名 {@code vectorQaEmbeddingPort} 是宿主的<b>覆盖点</b>——
     * 平台自带向量网关时换成自己的实现即可，路由与登记处都不必改。
     */
    @Bean
    @ConditionalOnMissingBean
    public VectorQaEmbeddingPort vectorQaEmbeddingPort(EmbeddingService embeddingService) {
        return new VectorQaEmbeddingAdapter(embeddingService);
    }

    /**
     * 作业登记处（批次 V7）：两条全局串行队列（向量化 / 子进程）+ 取消 + 删除 + 恢复。
     *
     * <p>⚠ 必须<b>先于</b> {@link #vectorQaService} 建：{@code VectorQaService} 的几个静态助手
     * 反过来被登记处调用（{@code equivalenceSnapshotOf}），但那是<b>静态</b>调用、不构成
     * Bean 之间的环；构造顺序仍然要 store → registry → service。
     */
    @Bean
    @ConditionalOnMissingBean
    public VectorQaJobRegistry vectorQaJobRegistry(VectorQaStore store, VectorQaEmbeddingPort embedding,
                                                   VectorQaWorkerLauncher launcher) {
        return new VectorQaJobRegistry(store, embedding, launcher, VectorQaLogSink.SYSTEM);
    }

    /**
     * 19 个端点的业务半（批次 V7）。
     *
     * <p>{@link WorkbookReader} 用 {@code ObjectProvider} 收口：它由
     * {@code WorkbookReaderConfiguration} 在 <b>classpath 上有 POI</b> 时才装配，
     * 缺席时 {@code VectorQaService} 的上传类端点给 501 {@code ORG_GRAPH_NOT_PORTED}
     * （既定口径），而不是启动就炸。
     */
    @Bean
    @ConditionalOnMissingBean
    public VectorQaService vectorQaService(VectorQaStore store, VectorQaJobRegistry registry,
                                           VectorQaEmbeddingPort embedding,
                                           ObjectProvider<WorkbookReader> workbookReader) {
        return new VectorQaService(store, registry, embedding, workbookReader.getIfAvailable());
    }

    /**
     * 路由表 + 响应外壳（批次 V7）。
     *
     * <p>19 条映射规则只在这一处；{@link VectorQaController} 是它的 Servlet 皮。
     * 独立成 Bean 是为了让宿主能整张表换掉（比如挂到自己的网关上），
     * 也让 {@code VectorQaRoutesGolden} 能直接构造一份来对拍。
     */
    @Bean
    @ConditionalOnMissingBean
    public VectorQaRouter vectorQaRouter(VectorQaService service) {
        return new VectorQaRouter(service, VectorQaLogSink.SYSTEM);
    }

    /**
     * {@code OPTIONS /api/vector-qa/**} 的唯一出口（批次 V8d）：在进 {@code DispatcherServlet}
     * <b>之前</b>把这一发交给 {@link VectorQaRouter}，答 <b>204 + 三条 CORS 头</b>，
     * 对位 Node {@code routes/vector-qa.js:973}。
     *
     * <p>⚠ <b>不能靠 controller 答</b>：方法级 {@code @RequestMapping} 不写 method 列表时，
     * spring-webmvc 6.1.14 的 {@code RequestMethodsRequestCondition} 对 {@code OPTIONS}
     * <b>判不匹配</b> ⇒ Spring 用自己的 {@code HttpOptionsHandler} 答
     * <b>200 + {@code Allow}</b>，{@code dispatch} 一次都不跑；写全 method 列表能进 handler，
     * 却又会被 {@code FrameworkServlet.doOptions} 补一条 {@code Allow}（契约是「正好三条头」）。
     * 两条实测现场见 {@link VectorQaOptionsFilter} 的类注释与 {@code VectorQaOptionsFilterTest}。
     *
     * <p>Bean 名 {@code vectorQaOptionsFilter} 是宿主的<b>覆盖点</b>：平台若自带统一 CORS 网关，
     * 覆盖掉即可——但那样 OPTIONS 就退回 <b>200 + {@code Allow}</b>，不是 Node 的 204
     * （{@code docs/04-integration-guide.md} §4 已记）。
     */
    @Bean
    @ConditionalOnMissingBean
    public VectorQaOptionsFilter vectorQaOptionsFilter(VectorQaRouter router) {
        return new VectorQaOptionsFilter(router);
    }

    /**
     * 启动时恢复一次 + 每小时清理一次过期任务（批次 V7），对位
     * {@code startVectorQaMaintenance()}。
     *
     * <p>{@code initMethod = "start"} = Node 的 {@code server.js} 在监听端口之前调那一次；
     * {@code destroyMethod = "stop"} 关掉守护定时器（它不挡 JVM 退出，但测试里一人一份
     * registry，不关会在同一个 surefire JVM 里攒线程）。
     *
     * <p>⚠ 批次 V8b 起这两个方法各多担一件事（Node 侧都没有对位物，是 §4.4「父死子亡」的
     * <b>父进程那一半</b>）：{@code start()} 另外装一个 JVM shutdown hook，
     * {@code stop()} 另外<b>先取消在跑与排队的作业</b>（SIGTERM → 5 s → SIGKILL）再摘 hook。
     * 于是宿主 {@code systemctl stop} / 重启时，fork 出来的计算子进程不会变成孤儿，
     * 盘上也不会停在 {@code status:"running"} 等下次启动的 reconcile。
     */
    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnMissingBean
    public VectorQaMaintenance vectorQaMaintenance(VectorQaJobRegistry registry) {
        return new VectorQaMaintenance(registry);
    }

    /**
     * {@code core} 的环境变量视图：键名与 Node 的 {@code process.env} 逐一对应。
     * 只放 {@code core} 真会读的键——缺键等价于 Node 侧 {@code process.env.X === undefined}。
     */
    private static Map<String, String> deployEnv(GraphBuilderProperties properties) {
        GraphBuilderProperties.Deploy.HugeGraph hugegraph = properties.getDeploy().getHugegraph();
        Map<String, String> env = new LinkedHashMap<>();
        // Neo4j 的 HTTP tx 通道按库名拼 URL（/db/{db}/tx），缺了会一律打到默认库 neo4j 上
        env.put("NEO4J_DEPLOY_DATABASE", properties.getDeploy().getNeo4j().getDatabase());
        env.put("HUGEGRAPH_DEPLOY_GRAPH", hugegraph.getGraph());
        env.put("HUGEGRAPH_DEPLOY_GRAPHSPACE", hugegraph.getGraphspace());
        env.put("HUGEGRAPH_DEPLOY_USER", hugegraph.getUsername());
        env.put("HUGEGRAPH_DEPLOY_PASSWORD", hugegraph.getPassword());
        env.put("HUGEGRAPH_API_STYLE", hugegraph.getApiStyle());
        // 留空即「未配置」：core 的 envInt(…, 1000) 会回落默认值，与 Node 的 process.env 缺键等价
        putIfFilled(env, "HUGEGRAPH_CLEAN_BATCH", hugegraph.getCleanBatch());
        // 闭合校验的两个灰度开关：留空即「未配置」，由 core 的 contentMode / leafStrictMode 回落默认 fail。
        // ⚠ 必须走 putIfFilled——写进空串会让 core 把 "" 当成显式配置，虽然结果同样是 fail，
        // 但 env 视图与 Node 的 process.env（键不存在）就不再等价，对拍会漂。
        putIfFilled(env, "CLOSURE_CONTENT_STRICT", properties.getDeploy().getClosureContentStrict());
        putIfFilled(env, "CLOSURE_STRICT_LEAF", properties.getDeploy().getClosureStrictLeaf());
        // 增量闭合加固的五类新检查（逐 ID 哈希 / ID 集合 / 向量库标量 / 向量新鲜度 / 多余属性）
        // 各自独立灰度，core 侧默认都是 warn（只告警不阻断），观察稳定后再逐个切 fail。
        putIfFilled(env, "CLOSURE_HASH_MODE", properties.getDeploy().getClosureHashMode());
        putIfFilled(env, "CLOSURE_ID_SET_MODE", properties.getDeploy().getClosureIdSetMode());
        putIfFilled(env, "CLOSURE_VECTOR_SCALARS", properties.getDeploy().getClosureVectorScalars());
        putIfFilled(env, "CLOSURE_VECTOR_FRESHNESS", properties.getDeploy().getClosureVectorFreshness());
        putIfFilled(env, "CLOSURE_PROPS_MODE", properties.getDeploy().getClosurePropsMode());
        // 部署清单的 L1 文件；留空由 core 回落 <cwd>/data/deploy-manifests.json
        putIfFilled(env, "ORG_GRAPH_MANIFEST_PATH", properties.getDeploy().getGraphManifestPath());
        return env;
    }

    /**
     * {@code deployEnv} + 模型侧的环境变量视图（批次 3A）。
     *
     * <p>{@code Llm} 的四个字段按 {@code LLM_*} 三件套 + {@code LLM_REASONING_EFFORT} 映射
     * （自定义网关就是这么认的），各厂商密钥与 embedding 端点走 {@code provider-keys} 直传表。
     * 只放 {@code core} 真会读的键——缺键等价于 Node 侧 {@code process.env.X === undefined}，
     * 所以空串一律不写进去（{@code LLM_KEY=""} 与未配置在 {@code LlmRoutes} 里都是"没有 key"）。
     *
     * <p>离线信封那四个键（{@code MODEL_MODE} / {@code OFFLINE_MODEL_CONFIG} /
     * {@code OFFLINE_MODEL_CONFIG_JSON} / {@code OFFLINE_MODEL_DEBUG}）已随离线模块整体删除。
     */
    private static Map<String, String> modelEnv(GraphBuilderProperties properties) {
        Map<String, String> env = deployEnv(properties);
        GraphBuilderProperties.Llm llm = properties.getLlm();
        putIfFilled(env, "LLM_MODEL", llm.getModel());
        putIfFilled(env, "LLM_KEY", llm.getApiKey());
        putIfFilled(env, "LLM_ENDPOINT", llm.getBaseUrl());
        putIfFilled(env, "LLM_REASONING_EFFORT", llm.getReasoningEffort());
        llm.getProviderKeys().forEach((key, value) -> putIfFilled(env, key, value));
        return env;
    }

    private static void putIfFilled(Map<String, String> env, String key, String value) {
        if (key != null && !key.isEmpty() && value != null && !value.isEmpty()) {
            env.put(key, value);
        }
    }
}

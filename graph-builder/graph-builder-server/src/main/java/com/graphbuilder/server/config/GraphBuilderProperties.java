package com.graphbuilder.server.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 配置项，前缀 {@code graph-builder}。
 *
 * <p>与 Node 侧环境变量的对应关系（迁移时按下表改写部署清单）：
 * <pre>
 * PORT                       → server.port
 * LOG_LEVEL                  → graph-builder.log-level（桥接给 AppLog，见 installLogLevel）
 * SLOW_REQUEST_MS            → graph-builder.slow-request-ms
 * data/（Node 侧硬编码）      → graph-builder.data-dir（双跑对拍时指向同一个 data 目录）
 * REQUIRE_PUBLISH_APPROVAL   → graph-builder.publish-approval-required
 * NEO4J_DEPLOY_URL           → graph-builder.deploy.neo4j.url
 * NEO4J_DEPLOY_USER          → graph-builder.deploy.neo4j.username
 * NEO4J_DEPLOY_PASSWORD      → graph-builder.deploy.neo4j.password
 * NEO4J_SSH_*                → graph-builder.deploy.neo4j.ssh.*（HOST/PORT/USER/PASSWORD/KEY_FILE/
 *                              LISTEN_PORT/FORWARD_HOST/FORWARD_PORT）
 * HUGEGRAPH_DEPLOY_URL       → graph-builder.deploy.hugegraph.url
 * HUGEGRAPH_DEPLOY_GRAPH     → graph-builder.deploy.hugegraph.graph
 * HUGEGRAPH_DEPLOY_GRAPHSPACE→ graph-builder.deploy.hugegraph.graphspace
 * HUGEGRAPH_DEPLOY_USER      → graph-builder.deploy.hugegraph.username
 * HUGEGRAPH_DEPLOY_PASSWORD  → graph-builder.deploy.hugegraph.password
 * HUGEGRAPH_API_STYLE        → graph-builder.deploy.hugegraph.api-style
 * HUGEGRAPH_SSH_*            → graph-builder.deploy.hugegraph.ssh.*
 * MILVUS_URL                 → graph-builder.deploy.milvus.url
 * MILVUS_COLLECTION          → graph-builder.deploy.milvus.collection
 * MILVUS_DB                  → graph-builder.deploy.milvus.db-name
 * MILVUS_INDEX               → graph-builder.deploy.milvus.index-type
 * MILVUS_DIM                 → graph-builder.deploy.milvus.dimension
 * MILVUS_METRIC              → graph-builder.deploy.milvus.metric
 * MILVUS_TOKEN / USER / PASSWORD → graph-builder.deploy.milvus.token / username / password
 * MILVUS_UPSERT_BATCH        → graph-builder.deploy.milvus.upsert-batch
 * MILVUS_PRUNE_BATCH         → graph-builder.deploy.milvus.prune-batch
 * MILVUS_SSH_*               → graph-builder.deploy.milvus.ssh.*
 * SCENE_VECTOR_GRAPH_ID      → graph-builder.deploy.scene-vector-graph-id
 * LLM_MODEL / LLM_*          → graph-builder.llm.*
 * LLM_ENDPOINT               → graph-builder.llm.base-url
 * LLM_KEY                    → graph-builder.llm.api-key
 * LLM_REASONING_EFFORT       → graph-builder.llm.reasoning-effort
 * </pre>
 */
@ConfigurationProperties(prefix = "graph-builder")
public class GraphBuilderProperties {

    /** 数据根目录，对应 Node 仓库的 {@code data/}。 */
    private Path dataDir = Paths.get("data");

    /** 发布是否需要审批（默认开启，治理底线）。 */
    private boolean publishApprovalRequired = true;

    /** 草稿历史保留份数。 */
    private int draftHistoryKeep = 10;

    /** 大载荷端点的请求体上限（字节），对应 LARGE_BODY_PATHS 的 64MB。 */
    private long largeBodyLimitBytes = 64L * 1024 * 1024;

    /** 普通端点请求体上限（字节）。 */
    private long defaultBodyLimitBytes = 1024 * 1024;

    /**
     * 业务日志级别（{@code debug|info|warn|error|silent}），对应 Node 的 {@code LOG_LEVEL}。
     *
     * <p><b>留空 = 不接管</b>：{@code AppLog} 继续读真环境变量并回落到 {@code info}。
     * 非空时在装配期桥接进去，于是「config.yml 里写」与「导出环境变量」两种部署写法效果一致。
     */
    private String logLevel = "";

    /**
     * 超过该耗时的请求额外记一条 {@code warn 慢请求}，对应 Node 的 {@code SLOW_REQUEST_MS}。
     * 慢请求往往就是用户感知到的「卡住」，排障优先看这条。
     */
    private long slowRequestMs = 5000L;

    /**
     * 内网服务令牌（{@code GRAPH_BUILDER_SERVICE_TOKEN}）。留空 = 不校验，
     * 独立部署零影响；WeKnora 反代与本服务必须配置同一个值，见
     * {@code ServiceTokenFilter}。
     */
    private String serviceToken = "";

    private final Llm llm = new Llm();
    private final Deploy deploy = new Deploy();
    private final Web web = new Web();
    private final Template template = new Template();
    private final VectorQa vectorQa = new VectorQa();

    public Path getDataDir() {
        return dataDir;
    }

    public void setDataDir(Path dataDir) {
        this.dataDir = dataDir;
    }

    public boolean isPublishApprovalRequired() {
        return publishApprovalRequired;
    }

    public void setPublishApprovalRequired(boolean publishApprovalRequired) {
        this.publishApprovalRequired = publishApprovalRequired;
    }

    public int getDraftHistoryKeep() {
        return draftHistoryKeep;
    }

    public void setDraftHistoryKeep(int draftHistoryKeep) {
        this.draftHistoryKeep = draftHistoryKeep;
    }

    public long getLargeBodyLimitBytes() {
        return largeBodyLimitBytes;
    }

    public void setLargeBodyLimitBytes(long largeBodyLimitBytes) {
        this.largeBodyLimitBytes = largeBodyLimitBytes;
    }

    public long getDefaultBodyLimitBytes() {
        return defaultBodyLimitBytes;
    }

    public void setDefaultBodyLimitBytes(long defaultBodyLimitBytes) {
        this.defaultBodyLimitBytes = defaultBodyLimitBytes;
    }

    public String getLogLevel() {
        return logLevel;
    }

    public void setLogLevel(String logLevel) {
        this.logLevel = logLevel;
    }

    public long getSlowRequestMs() {
        return slowRequestMs;
    }

    public void setSlowRequestMs(long slowRequestMs) {
        this.slowRequestMs = slowRequestMs;
    }

    public String getServiceToken() {
        return serviceToken;
    }

    public void setServiceToken(String serviceToken) {
        this.serviceToken = serviceToken == null ? "" : serviceToken;
    }

    public Llm getLlm() {
        return llm;
    }

    public Deploy getDeploy() {
        return deploy;
    }

    public Web getWeb() {
        return web;
    }

    public Template getTemplate() {
        return template;
    }

    public VectorQa getVectorQa() {
        return vectorQa;
    }

    /**
     * 模板库。
     *
     * <p>{@code builtinDir} 是 jar 内置模板库的 classpath 目录——构建期由
     * {@code graph-builder-server/pom.xml} 从仓内 {@code data/graph-builder-templates/}
     * 拷进 jar，启动时把数据目录里<b>缺的</b>同名文件补出来。于是全新的空数据目录
     * 也能立刻注册资产，不必先手工铺模板；已有文件一律不覆盖，你在 {@code data/} 里
     * 改过的模板不会被 jar 里那份顶掉。
     *
     * <p>{@code defaultKey} 是注册资产时的兜底模板 key。<b>默认空 = 关闭</b>：Node 版在
     * {@code templateKey / template / copyFrom} 三选一都缺时给 400
     * {@code ORG_GRAPH_TEMPLATE_REQUIRED}（{@code routes/org-graph.js:3632}），
     * 这条契约被 {@code OrgGraphServiceAssetTest.registerAssetWithoutTemplateSourceFails} 钉着。
     * 开启即<b>刻意偏离</b> Node，只建议在 Node 版已下线的纯 Java 部署里打开
     * （{@code DEFAULT_TEMPLATE_KEY=template.intent.v4}）。
     */
    public static class Template {

        /** jar 内置模板库的 classpath 目录；空 = 不做启动期播种。 */
        private String builtinDir = "graph-builder-templates";

        /** 注册资产未指定模板来源时的兜底 key（= 模板文件名去掉 {@code .json}）；空 = 关闭。 */
        private String defaultKey = "";

        public String getBuiltinDir() {
            return builtinDir;
        }

        public void setBuiltinDir(String builtinDir) {
            this.builtinDir = builtinDir;
        }

        public String getDefaultKey() {
            return defaultKey;
        }

        public void setDefaultKey(String defaultKey) {
            this.defaultKey = defaultKey;
        }
    }

    /**
     * 前端产物托管。{@code web/} 已随仓库一起迁入（Node 版 graph-builder 仓待废弃），
     * 独立部署时由本服务同源托管，省掉 nginx / caddy 一层。
     *
     * <p>判据是<b>目录里有没有 {@code index.html}</b>：没有就整体退避，服务仍是纯 API 形态，
     * 未匹配路径继续走 404 契约而不是返回 index.html（docs/04-integration-guide.md §5.3）。
     *
     * <p><b>默认值刻意留空</b>（{@code null}），仓内 {@code web/dist} 这个默认只写在
     * {@code application.yml} 里：宿主以 starter 方式集成时不加载本仓 yml ⇒ 托管天然关闭，
     * 不会因为宿主工作目录下碰巧有个同名 {@code web/dist} 就多出一个 {@code /**} 兜底 handler
     * 把宿主自己的 SPA 路由盖掉。独立部署走本仓 yml ⇒ 默认开。
     * 显式关掉用 {@code WEB_DIST_DIR=}（空串，见 {@code WebStaticConfigurationTest}）。
     */
    public static class Web {

        /** 前端构建产物目录，相对路径按进程工作目录解析；{@code null} / 空 = 不托管。 */
        private Path distDir;

        /** 文档静态目录（{@code /docs/*}），{@code null} / 空 = 不托管。 */
        private Path docsDir;

        /**
         * 独立工具页目录（{@code /tools/*}）。
         *
         * <p>Node 版固定托管 {@code web/public/tools}（Vite 构建时才拷进 dist），
         * 所以没构建前端也能直接打开工具页；这里默认同样指向源目录，
         * 并在 {@code /tools/**} 上独立注册，优先级高于 {@code /**} 的 dist 托管。
         */
        private Path toolsDir;

        public Path getDistDir() {
            return distDir;
        }

        public void setDistDir(Path distDir) {
            this.distDir = distDir;
        }

        public Path getDocsDir() {
            return docsDir;
        }

        public void setDocsDir(Path docsDir) {
            this.docsDir = docsDir;
        }

        public Path getToolsDir() {
            return toolsDir;
        }

        public void setToolsDir(Path toolsDir) {
            this.toolsDir = toolsDir;
        }
    }

    /** 模型通道配置（公网 / OpenAI 兼容网关）。离线 / 私有接口请另注册 {@code LlmClient} Bean。 */
    public static class Llm {

        private String model;
        private String baseUrl;
        private String path = "/chat/completions";
        private String apiKey;
        private String provider = "custom";
        /** 思考型模型的思考强度；{@code off} 表示不传该字段。 */
        private String reasoningEffort = "low";
        private int maxTokens = 8192;
        private long timeoutMillis = 300_000L;
        /**
         * 各厂商密钥与可选端点的直传表，键名就是 Node 的环境变量名
         * （{@code DEEPSEEK_KEY} / {@code QWEN_KEY} / {@code KIMI_KEY} / {@code GLM_KEY} /
         * {@code VOLCANO_KEY} / {@code SILICONFLOW_KEY} / {@code QWEN_EMBEDDING_API_KEY} /
         * {@code QWEN_EMBEDDING_ENDPOINT} / {@code QWEN_EMBEDDING_MODEL} /
         * {@code QWEN_EMBEDDING_DIM} /
         * {@code QWEN_EMBEDDING_API_STYLE} / {@code SILICONFLOW_EMBEDDING_MODEL} /
         * {@code INTENT_EMBEDDING_ROUTE}）。
         *
         * <p>之所以是一张开放的表而不是逐个字段：路由表（{@code LlmRoutes}）认的就是这些键名，
         * 逐个建字段等于把 17 条路由的密钥槽位再抄一遍，漏一个就静默降级。
         */
        private final Map<String, String> providerKeys = new LinkedHashMap<>();

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getProvider() {
            return provider;
        }

        public void setProvider(String provider) {
            this.provider = provider;
        }

        public Map<String, String> getProviderKeys() {
            return providerKeys;
        }

        public String getReasoningEffort() {
            return reasoningEffort;
        }

        public void setReasoningEffort(String reasoningEffort) {
            this.reasoningEffort = reasoningEffort;
        }

        public int getMaxTokens() {
            return maxTokens;
        }

        public void setMaxTokens(int maxTokens) {
            this.maxTokens = maxTokens;
        }

        public long getTimeoutMillis() {
            return timeoutMillis;
        }

        public void setTimeoutMillis(long timeoutMillis) {
            this.timeoutMillis = timeoutMillis;
        }
    }

    /** 部署目标连接配置。 */
    public static class Deploy {

        /**
         * 部署时强制使用的 graphId（对应 {@code SCENE_VECTOR_GRAPH_ID}）。
         * 留空则回落到「资产解析出的 graphId」，见 routes/org-graph.js 的 deploy-graph 分支。
         */
        private String sceneVectorGraphId = "";

        /**
         * 部署内容级闭合校验灰度（对应 {@code CLOSURE_CONTENT_STRICT}）。
         *
         * <p>Scene 业务字段 / SceneText 文本 / 关系边端点身份逐条比对的开关：
         * {@code fail}（core 侧默认）= 不一致计入闭合失败；{@code warn} = 只告警不阻断；
         * {@code skip} = 不采集不校验。留空即「未配置」，由 core 回落默认值。
         */
        private String closureContentStrict = "";

        /**
         * {@code FunctionLeaf} 严格相等灰度（对应 {@code CLOSURE_STRICT_LEAF}）。
         *
         * <p>{@code fail}（core 侧默认）= 多出的历史 {@code FunctionLeaf} 也计入闭合失败；
         * {@code warn} = 多出只告警（<b>少写仍算失败</b>）。留空即「未配置」。
         */
        private String closureStrictLeaf = "";

        /**
         * 逐 ID 内容哈希灰度（对应 {@code CLOSURE_HASH_MODE}）。
         *
         * <p>{@code warn}（core 侧默认，首版只告警不阻断）/ {@code fail} / {@code off}。
         * 留空即「未配置」，由 core 回落默认值。
         */
        private String closureHashMode = "";

        /** ID 集合相等灰度（对应 {@code CLOSURE_ID_SET_MODE}）；与逐 ID 哈希互补。 */
        private String closureIdSetMode = "";

        /** Milvus 标量闭合灰度（对应 {@code CLOSURE_VECTOR_SCALARS}）。 */
        private String closureVectorScalars = "";

        /** 向量新鲜度抽样灰度（对应 {@code CLOSURE_VECTOR_FRESHNESS}）。 */
        private String closureVectorFreshness = "";

        /** 多余属性检测灰度（对应 {@code CLOSURE_PROPS_MODE}）。 */
        private String closurePropsMode = "";

        /**
         * 部署清单的 L1 文件路径（对应 {@code ORG_GRAPH_MANIFEST_PATH}）。
         *
         * <p>留空则回落到 {@code <工作目录>/data/deploy-manifests.json}；
         * 单测/联调把它指向临时文件，避免污染 {@code data/}。
         */
        private String graphManifestPath = "";

        private final Neo4j neo4j = new Neo4j();
        private final HugeGraph hugegraph = new HugeGraph();
        private final Milvus milvus = new Milvus();

        public String getSceneVectorGraphId() {
            return sceneVectorGraphId;
        }

        public void setSceneVectorGraphId(String sceneVectorGraphId) {
            this.sceneVectorGraphId = sceneVectorGraphId;
        }

        public String getClosureContentStrict() {
            return closureContentStrict;
        }

        public void setClosureContentStrict(String closureContentStrict) {
            this.closureContentStrict = closureContentStrict;
        }

        public String getClosureStrictLeaf() {
            return closureStrictLeaf;
        }

        public void setClosureStrictLeaf(String closureStrictLeaf) {
            this.closureStrictLeaf = closureStrictLeaf;
        }

        public String getClosureHashMode() {
            return closureHashMode;
        }

        public void setClosureHashMode(String closureHashMode) {
            this.closureHashMode = closureHashMode;
        }

        public String getClosureIdSetMode() {
            return closureIdSetMode;
        }

        public void setClosureIdSetMode(String closureIdSetMode) {
            this.closureIdSetMode = closureIdSetMode;
        }

        public String getClosureVectorScalars() {
            return closureVectorScalars;
        }

        public void setClosureVectorScalars(String closureVectorScalars) {
            this.closureVectorScalars = closureVectorScalars;
        }

        public String getClosureVectorFreshness() {
            return closureVectorFreshness;
        }

        public void setClosureVectorFreshness(String closureVectorFreshness) {
            this.closureVectorFreshness = closureVectorFreshness;
        }

        public String getClosurePropsMode() {
            return closurePropsMode;
        }

        public void setClosurePropsMode(String closurePropsMode) {
            this.closurePropsMode = closurePropsMode;
        }

        public String getGraphManifestPath() {
            return graphManifestPath;
        }

        public void setGraphManifestPath(String graphManifestPath) {
            this.graphManifestPath = graphManifestPath;
        }

        public Neo4j getNeo4j() {
            return neo4j;
        }

        public HugeGraph getHugegraph() {
            return hugegraph;
        }

        public Milvus getMilvus() {
            return milvus;
        }

        public static class Neo4j {
            private String url;
            private String username = "neo4j";
            private String password = "";
            private String database = "neo4j";
            private final SshTunnel ssh = new SshTunnel(17687, 7687);

            public SshTunnel getSsh() {
                return ssh;
            }

            public String getUrl() {
                return url;
            }

            public void setUrl(String url) {
                this.url = url;
            }

            public String getUsername() {
                return username;
            }

            public void setUsername(String username) {
                this.username = username;
            }

            public String getPassword() {
                return password;
            }

            public void setPassword(String password) {
                this.password = password;
            }

            public String getDatabase() {
                return database;
            }

            public void setDatabase(String database) {
                this.database = database;
            }
        }

        public static class HugeGraph {
            private String url;
            private String graph = "hugegraph";
            private String graphspace = "DEFAULT";
            private String username = "";
            private String password = "";
            /** HugeGraph REST 风格：{@code legacy}（0.11 及以前）/ {@code modern}。 */
            private String apiStyle = "legacy";
            /**
             * 整库清理的单批顶点数（对应 {@code HUGEGRAPH_CLEAN_BATCH}）——<b>原始文本</b>，不是 int。
             *
             * <p>留空 = 键不存在，core 的 {@code envInt("HUGEGRAPH_CLEAN_BATCH", 100)} 回落 100，
             * 与 Node 完全同口径；声明成 int 会让「未配置」变成 {@code 0}，被 {@code clampBatch}
             * 抬到下限，语义就漂了（同 {@code NEO4J_SSH_DEBUG} 用 String 的理由）。
             *
             * <p><b>别调大</b>：HugeGraph 服务端 {@code evaluationTimeout=30s} 是硬上限，
             * 且同一 {@code graph_id} 留下的顶点越多 drop 越慢——实测（33k 顶点库）
             * 100≈0.3s / 300≈29.5s / 500 直接超时并整批回滚（上游 commit {@code b840d5e}
             * 因此把默认值从 1000 一路降到 100）。
             */
            private String cleanBatch = "";
            private final SshTunnel ssh = new SshTunnel(18080, 8080);

            public SshTunnel getSsh() {
                return ssh;
            }

            public String getApiStyle() {
                return apiStyle;
            }

            public void setApiStyle(String apiStyle) {
                this.apiStyle = apiStyle;
            }

            public String getCleanBatch() {
                return cleanBatch;
            }

            public void setCleanBatch(String cleanBatch) {
                this.cleanBatch = cleanBatch;
            }

            public String getUrl() {
                return url;
            }

            public void setUrl(String url) {
                this.url = url;
            }

            public String getGraph() {
                return graph;
            }

            public void setGraph(String graph) {
                this.graph = graph;
            }

            public String getGraphspace() {
                return graphspace;
            }

            public void setGraphspace(String graphspace) {
                this.graphspace = graphspace;
            }

            public String getUsername() {
                return username;
            }

            public void setUsername(String username) {
                this.username = username;
            }

            public String getPassword() {
                return password;
            }

            public void setPassword(String password) {
                this.password = password;
            }
        }

        public static class Milvus {
            private String url;
            private String collection = "graph_scene_text";
            private String dbName = "";
            private String indexType = "HNSW";
            private String metric = "COSINE";
            private int dimension = 1024;
            /** Node: {@code Number(MILVUS_UPSERT_BATCH) || 500}。 */
            private int upsertBatch = 500;
            /** Node: {@code Number(MILVUS_PRUNE_BATCH) || 500}。 */
            private int pruneBatch = 500;
            private String token = "";
            private String username = "";
            private String password = "";
            private final SshTunnel ssh = new SshTunnel(19531, 19530);

            public SshTunnel getSsh() {
                return ssh;
            }

            public String getMetric() {
                return metric;
            }

            public void setMetric(String metric) {
                this.metric = metric;
            }

            public int getPruneBatch() {
                return pruneBatch;
            }

            public void setPruneBatch(int pruneBatch) {
                this.pruneBatch = pruneBatch;
            }

            public String getToken() {
                return token;
            }

            public void setToken(String token) {
                this.token = token;
            }

            public String getUsername() {
                return username;
            }

            public void setUsername(String username) {
                this.username = username;
            }

            public String getPassword() {
                return password;
            }

            public void setPassword(String password) {
                this.password = password;
            }

            public String getUrl() {
                return url;
            }

            public void setUrl(String url) {
                this.url = url;
            }

            public String getCollection() {
                return collection;
            }

            public void setCollection(String collection) {
                this.collection = collection;
            }

            public String getDbName() {
                return dbName;
            }

            public void setDbName(String dbName) {
                this.dbName = dbName;
            }

            public String getIndexType() {
                return indexType;
            }

            public void setIndexType(String indexType) {
                this.indexType = indexType;
            }

            public int getDimension() {
                return dimension;
            }

            public void setDimension(int dimension) {
                this.dimension = dimension;
            }

            public int getUpsertBatch() {
                return upsertBatch;
            }

            public void setUpsertBatch(int upsertBatch) {
                this.upsertBatch = upsertBatch;
            }
        }

        /**
         * 进程内 SSH 本地转发配置（对应 {@code tools/*-ssh-tunnel.js} 的 {@code readConfig()}）。
         *
         * <p>三个后端的默认监听 / 转发端口不同（Neo4j 17687→7687、HugeGraph 18080→8080、
         * Milvus 19531→19530），因此默认值由各自的字段初始化器传入，配置类本身不写死。
         *
         * <p>{@code host} 留空即「不建隧道」：此时部署目标只在配了直连 URL 时可用，
         * 与 Node 的 {@code availableTargets()} 判定完全一致。
         */
        public static class SshTunnel {

            private String host = "";
            private int port = 22;
            private String username = "root";
            private String password = "";
            private String keyFile = "";
            private int listenPort;
            private String forwardHost = "127.0.0.1";
            private int forwardPort;
            private String debug = "";

            public SshTunnel() {
                this(0, 0);
            }

            public SshTunnel(int listenPort, int forwardPort) {
                this.listenPort = listenPort;
                this.forwardPort = forwardPort;
            }

            public String getHost() {
                return host;
            }

            public void setHost(String host) {
                this.host = host;
            }

            public int getPort() {
                return port;
            }

            public void setPort(int port) {
                this.port = port;
            }

            public String getUsername() {
                return username;
            }

            public void setUsername(String username) {
                this.username = username;
            }

            public String getPassword() {
                return password;
            }

            public void setPassword(String password) {
                this.password = password;
            }

            public String getKeyFile() {
                return keyFile;
            }

            public void setKeyFile(String keyFile) {
                this.keyFile = keyFile;
            }

            public int getListenPort() {
                return listenPort;
            }

            public void setListenPort(int listenPort) {
                this.listenPort = listenPort;
            }

            public String getForwardHost() {
                return forwardHost;
            }

            public void setForwardHost(String forwardHost) {
                this.forwardHost = forwardHost;
            }

            public int getForwardPort() {
                return forwardPort;
            }

            public void setForwardPort(int forwardPort) {
                this.forwardPort = forwardPort;
            }

            /**
             * SSH 协议级调试日志开关的<b>原始文本</b>。
             *
             * <p>刻意用 {@code String} 而不是 {@code boolean}：Node 的判据是
             * {@code process.env.NEO4J_SSH_DEBUG === 'true'}（严格字符串相等），
             * 而 Spring 对 boolean 的宽松绑定会把 {@code yes} / {@code on} / {@code 1}
             * 也当成真——那会让 {@code NEO4J_SSH_DEBUG=yes} 在两侧行为分叉。
             * 只有 Neo4j 通道在 yml 里绑了这个键，另两个通道 Node 侧根本没有该开关。
             */
            public String getDebug() {
                return debug;
            }

            public void setDebug(String debug) {
                this.debug = debug;
            }
        }
    }

    /**
     * 向量质检（{@code /api/vector-qa/*}，批次 V6/V7）。
     *
     * <p>Node 侧这几项散在两个地方：任务根目录是
     * {@code tools/vector-qa/store.js:20} 的 {@code process.env.VECTOR_QA_DATA_DIR}，
     * 子进程的信号等待是 {@code routes/vector-qa.js:32} 的 {@code KILL_WAIT_MS}；
     * 「子进程的 JVM 参数」在 Node 侧<b>根本没有对应物</b>
     * （{@code spawn(process.execPath, …)} 不吃 JVM 参数）——它是 V6 那条
     * 「fork JVM 冷启 0.3–1 s」取舍留下的配置口，缺省值见
     * {@code ForkedJvmVectorQaWorker.DEFAULT_JVM_ARGS}。
     */
    public static class VectorQa {

        /** 任务根目录；{@code null} = 落在 {@code <data-dir>/vector-qa/tasks}。 */
        private Path dataDir;

        private final Worker worker = new Worker();

        public Path getDataDir() {
            return dataDir;
        }

        public void setDataDir(Path dataDir) {
            // 空串（yml 里 ${VECTOR_QA_DATA_DIR:} 没给值时）要折成 null，
            // 否则 Paths.get("") 会把任务根钉在进程的工作目录上。
            this.dataDir = dataDir == null || dataDir.toString().isEmpty() ? null : dataDir;
        }

        public Worker getWorker() {
            return worker;
        }

        /** 计算子进程（{@code ForkedJvmVectorQaWorker}）的两个旋钮。 */
        public static class Worker {

            /** 传给子进程 JVM 的参数串（按空白切分）。 */
            private String jvmArgs = "-Xshare:auto -XX:TieredStopAtLevel=1";

            /** SIGTERM 之后等多久升级到 SIGKILL（毫秒）。 */
            private long killWaitMillis = 5000L;

            public String getJvmArgs() {
                return jvmArgs;
            }

            public void setJvmArgs(String jvmArgs) {
                this.jvmArgs = jvmArgs;
            }

            public long getKillWaitMillis() {
                return killWaitMillis;
            }

            public void setKillWaitMillis(long killWaitMillis) {
                this.killWaitMillis = killWaitMillis;
            }
        }
    }
}

package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;

import java.nio.file.Path;

/**
 * {@code deployDocument} 的参数包，逐键对应 Node 的解构：
 * {@code { document, graphId, target, batch, steps, prebuilt, vectorStore, onProgress,
 *  mode, diff, clean, storeEmbedding, template, client, manifestPath, baselineCounts }}。
 *
 * <p>刻意做成不可变对象 + 链式 {@code withXxx}，而不是 {@code ObjectNode}：
 * {@code vectorStore} 是活的 {@link VectorStore} 实例、{@code onProgress} 是回调，
 * 两者都塞不进 JSON。其余四个键保持 {@code JsonNode} 原样，因为后端会按 JS 的
 * {@code Object.assign({vectors:true, tree:true}, opts.steps)} 口径合并默认值，
 * 键的存在与否（{@code undefined}）本身就是语义。
 */
public final class DeployRequest {

    private final JsonNode document;
    private final String graphId;
    private final JsonNode target;
    private final Double batch;
    private final JsonNode steps;
    private final JsonNode prebuilt;
    private final VectorStore vectorStore;
    private final DeployProgress onProgress;
    private final String mode;
    private final JsonNode diff;
    private final JsonNode clean;
    private final JsonNode storeEmbedding;
    private final JsonNode template;
    private final HugeGraphClient client;
    private final Path manifestPath;
    private final JsonNode baselineCounts;

    private DeployRequest(Builder builder) {
        this.document = builder.document;
        this.graphId = builder.graphId;
        this.target = builder.target;
        this.batch = builder.batch;
        this.steps = builder.steps;
        this.prebuilt = builder.prebuilt;
        this.vectorStore = builder.vectorStore;
        this.onProgress = builder.onProgress;
        this.mode = builder.mode;
        this.diff = builder.diff;
        this.clean = builder.clean;
        this.storeEmbedding = builder.storeEmbedding;
        this.template = builder.template;
        this.client = builder.client;
        this.manifestPath = builder.manifestPath;
        this.baselineCounts = builder.baselineCounts;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 待部署的图文档（通常是已发布版本的 {@code content.json}）。 */
    public JsonNode document() {
        return document;
    }

    /** 消费端 graphId；后端各自做 {@code String(x || '').trim()} 与非空校验。 */
    public String graphId() {
        return graphId;
    }

    /** {@code graph-deployer.targetFromEnv} 的产物（含连接信息与 {@code backend} 键）。 */
    public JsonNode target() {
        return target == null ? Json.obj() : target;
    }

    /** 批量大小；null 表示未传，由后端回落到各自默认值。 */
    public Double batch() {
        return batch;
    }

    /** 步骤开关 {@code {vectors, tree, sceneMeta, clean}}；null 表示未传。 */
    public JsonNode steps() {
        return steps;
    }

    /** 预构建产物 {@code {tree, embedded, stats}}；null 表示未传，由后端现场构建。 */
    public JsonNode prebuilt() {
        return prebuilt;
    }

    /** 外置向量库（HugeGraph 通道必需，Neo4j 原生通道传 null）。 */
    public VectorStore vectorStore() {
        return vectorStore;
    }

    public DeployProgress onProgress() {
        return DeployProgress.orNoop(onProgress);
    }

    /** {@code opts.mode}：只有字面量 {@code "incremental"} 会触发增量分支，其余一律按全量。 */
    public String mode() {
        return mode;
    }

    /** {@code opts.diff}：增量差异清单（{@code GraphDeployDiff} 的产物）。null 表示未传。 */
    public JsonNode diff() {
        return diff;
    }

    /**
     * {@code opts.clean}：Node 的判据是 {@code opts.clean !== false}——**严格布尔**，
     * 因此这里保留 {@code JsonNode} 原样，缺省（null）与 {@code true} 都表示「允许预清理」。
     */
    public JsonNode clean() {
        return clean;
    }

    /** {@code opts.storeEmbedding}：Node 的判据是 {@code === true}，同样保留原样。 */
    public JsonNode storeEmbedding() {
        return storeEmbedding;
    }

    /** {@code opts.template}：模板，只被 {@code buildTreeRows} 的边属性白名单用到。 */
    public JsonNode template() {
        return template;
    }

    /**
     * {@code opts.client}：调用方注入的 HugeGraph 客户端（编排层复用同一条连接时用）。
     *
     * <p>只有 HugeGraph 通道认这个键；Neo4j 通道的连接是在 {@code deployDocument} 内部建的。
     * Node 侧还支持 {@code target.client}，但 {@code target} 在 Java 里是 {@code JsonNode}，
     * 装不下活对象，因此统一收到这个字段上（见 docs/01-module-mapping.md §6）。
     */
    public HugeGraphClient client() {
        return client;
    }

    /**
     * {@code opts.manifestPath}：部署清单的 L1 文件路径。
     *
     * <p>null（Node 的 {@code undefined}）时由 {@link DeployManifest#defaultManifestPath} 兜底，
     * 即读环境变量 {@code ORG_GRAPH_MANIFEST_PATH}，再回落 {@code <cwd>/data/deploy-manifests.json}。
     * 单测显式传临时文件，避免污染 {@code data/}。
     */
    public Path manifestPath() {
        return manifestPath;
    }

    /**
     * {@code opts.baselineCounts}：路由侧预先算好的基线计数（{@code {nodes, edges, scenes, sceneTexts}}）。
     *
     * <p>后端读完清单后用它做可信度门禁（{@link DeployManifest#evaluateBaselineGate}）；
     * null / 缺省时门禁直接放行（CLI 等场景无法判定基线）。
     */
    public JsonNode baselineCounts() {
        return baselineCounts;
    }

    /** 可变建造器：调用方按需设置，未设置的键在 JSON 语义下等价于 {@code undefined}。 */
    public static final class Builder {

        private JsonNode document;
        private String graphId;
        private JsonNode target;
        private Double batch;
        private JsonNode steps;
        private JsonNode prebuilt;
        private VectorStore vectorStore;
        private DeployProgress onProgress;
        private String mode;
        private JsonNode diff;
        private JsonNode clean;
        private JsonNode storeEmbedding;
        private JsonNode template;
        private HugeGraphClient client;
        private Path manifestPath;
        private JsonNode baselineCounts;

        public Builder document(JsonNode value) {
            this.document = value;
            return this;
        }

        public Builder graphId(String value) {
            this.graphId = value;
            return this;
        }

        public Builder target(JsonNode value) {
            this.target = value;
            return this;
        }

        public Builder batch(Double value) {
            this.batch = value;
            return this;
        }

        public Builder steps(JsonNode value) {
            this.steps = value;
            return this;
        }

        public Builder prebuilt(JsonNode value) {
            this.prebuilt = value;
            return this;
        }

        public Builder vectorStore(VectorStore value) {
            this.vectorStore = value;
            return this;
        }

        public Builder onProgress(DeployProgress value) {
            this.onProgress = value;
            return this;
        }

        public Builder mode(String value) {
            this.mode = value;
            return this;
        }

        public Builder diff(JsonNode value) {
            this.diff = value;
            return this;
        }

        public Builder clean(JsonNode value) {
            this.clean = value;
            return this;
        }

        public Builder storeEmbedding(JsonNode value) {
            this.storeEmbedding = value;
            return this;
        }

        public Builder template(JsonNode value) {
            this.template = value;
            return this;
        }

        public Builder client(HugeGraphClient value) {
            this.client = value;
            return this;
        }

        public Builder manifestPath(Path value) {
            this.manifestPath = value;
            return this;
        }

        public Builder baselineCounts(JsonNode value) {
            this.baselineCounts = value;
            return this;
        }

        public DeployRequest build() {
            return new DeployRequest(this);
        }
    }
}

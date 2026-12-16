package com.graphbuilder.server.store;

import com.graphbuilder.server.config.GraphBuilderProperties;

import java.nio.file.Path;

/**
 * 数据目录布局（与 Node 侧 {@code data/} 完全一致，两边可共用同一份数据目录）。
 *
 * <pre>
 * &lt;data-dir&gt;/
 * ├── graph-assets-registry.json          资产注册表
 * ├── graph-builder-templates/            模板库（注册新资产时可选的 schema 来源）
 * └── graphs/org/
 *     └── custom/&lt;assetId&gt;/
 *         ├── template.json               私有模板（与模板库解耦）
 *         ├── org-graph-manifest.json     版本链 + active 指针 + 审计日志
 *         ├── org-graph-v{N}.json         已发布版本（只读）
 *         ├── drafts/org-graph-draft.json 工作草稿
 *         ├── drafts/source-model.json    草稿源模型
 *         ├── drafts/history/             草稿历史归档
 *         ├── drafts/extract-cache/       抽取断点缓存（<sha1>.json，7 天 TTL）
 *         └── quality/                    质检报告 / 豁免 / LLM 缓存
 * </pre>
 */
public final class DataPaths {

    private final GraphBuilderProperties properties;
    private final Path dataDir;

    public DataPaths(GraphBuilderProperties properties) {
        this.properties = properties;
        this.dataDir = properties.getDataDir().toAbsolutePath().normalize();
    }

    public Path dataDir() {
        return dataDir;
    }

    public Path registryFile() {
        return dataDir.resolve("graph-assets-registry.json");
    }

    public Path templateLibraryDir() {
        return dataDir.resolve("graph-builder-templates");
    }

    public Path orgStorageDir() {
        return dataDir.resolve("graphs").resolve("org");
    }

    public Path assetStorageDir(String assetId) {
        return orgStorageDir().resolve("custom").resolve(assetId);
    }

    public Path assetTemplate(String assetId) {
        return assetStorageDir(assetId).resolve("template.json");
    }

    public Path manifest(String assetId) {
        return assetStorageDir(assetId).resolve("org-graph-manifest.json");
    }

    public Path draft(String assetId) {
        return assetStorageDir(assetId).resolve("drafts").resolve("org-graph-draft.json");
    }

    /**
     * 抽取断点缓存目录（Node: {@code path.join(path.dirname(a.draftPath), 'extract-cache')}）。
     *
     * <p>与草稿同层：一次抽取任务按 {@code <sha1>.json} 落盘逐块结果，重试只补未完成 / 失败的块，
     * 因此缓存必须跟资产走、不能进全局临时目录（换资产复用同一份块结果是错的）。
     */
    public Path extractCacheDir(String assetId) {
        return assetStorageDir(assetId).resolve("drafts").resolve("extract-cache");
    }

    public Path draftHistoryDir(String assetId) {
        return assetStorageDir(assetId).resolve("drafts").resolve("history");
    }

    public Path draftSourceModel(String assetId) {
        return assetStorageDir(assetId).resolve("drafts").resolve("source-model.json");
    }

    public Path stagedSourceModel(String assetId) {
        return assetStorageDir(assetId).resolve("drafts").resolve("source-model.staged.json");
    }

    public Path versionFile(String assetId, String version) {
        return assetStorageDir(assetId).resolve(version + ".json");
    }

    public Path versionSourceModel(String assetId, String version) {
        return assetStorageDir(assetId).resolve(version + ".source.json");
    }

    public Path qualityDir(String assetId, String name) {
        return assetStorageDir(assetId).resolve("quality").resolve(name);
    }

    /**
     * 向量质检的任务根目录（批次 V7）。
     *
     * <p>对位 Node 的 {@code tools/vector-qa/store.js:20}：
     * {@code process.env.VECTOR_QA_DATA_DIR || <repo>/data/vector-qa/tasks}。
     * 环境变量那半在 Java 侧变成配置键 {@code graph-builder.vector-qa.data-dir}
     * （yml 里绑 {@code ${VECTOR_QA_DATA_DIR:}}，于是环境变量仍然管用）；
     * 没配就落在数据根下的 {@code vector-qa/tasks}——两边可以共用同一份数据目录。
     */
    public Path vectorQaTasksDir() {
        Path override = properties.getVectorQa().getDataDir();
        Path root = override == null ? dataDir.resolve("vector-qa").resolve("tasks") : override;
        return root.toAbsolutePath().normalize();
    }

    /**
     * 运行时消费端按 {@code data/graphs/{graphId}.json} 直读文件，
     * 例：自建资产 v3 → {@code org/custom/<assetId>/org-graph-v3}。
     */
    public String assetGraphId(String assetId, String version) {
        Path file = versionFile(assetId, version);
        String relative = orgStorageDir().relativize(file).toString().replace('\\', '/');
        if (relative.endsWith(".json")) {
            relative = relative.substring(0, relative.length() - ".json".length());
        }
        return "org/" + relative;
    }
}

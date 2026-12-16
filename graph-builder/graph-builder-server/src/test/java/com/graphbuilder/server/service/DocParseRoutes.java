package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.llm.LlmRoute;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.server.adapter.PdfBoxTextExtractor;
import com.graphbuilder.server.adapter.PoiDocxTextExtractor;
import com.graphbuilder.server.adapter.PoiXlsxTextExtractor;
import com.graphbuilder.server.adapter.SimpleXlsxWriter;
import com.graphbuilder.server.spi.DocumentTextExtractor;
import com.graphbuilder.server.spi.DocumentTextExtractors;
import com.graphbuilder.server.store.AssetDefinition;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.store.DataPaths;
import com.graphbuilder.server.web.OrgGraphController;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 2D 路由面对拍的夹具：装载 {@code parity/dump-docparse.js} F 段在 Node 版
 * {@code routes/org-graph.js} 上实跑产出的 golden，并铺一份逐字段对应的三资产目录树。
 *
 * <p>夹具树与 {@code ApplyRoutes} 的三资产树<b>刻意不同</b>，差异都是这批端点的语义逼出来的：
 * <ul>
 *   <li>manifest 与两个已发布版本<b>平铺在资产目录</b>，因为只有 {@code source-model/export}
 *       的 {@code scope=version} 分支会去读版本配对快照；</li>
 *   <li>{@code org-graph-v1} 故意<b>不带</b> {@code .source.json}——这是「版本发布早于 SourceModel
 *       落盘」的历史资产形状，必须落到 404 {@code SOURCE_MODEL_NOT_FOUND} 而不是
 *       {@code VERSION_NOT_FOUND}；</li>
 *   <li>asset-c 只有草稿文档、没有源表，专门驱动 {@code graph-backfill} 反推分支。</li>
 * </ul>
 *
 * <p>归一沿用 {@link EnhanceRoutes#normalized}（ID / 时间戳 / 落盘树三套口径），
 * 本类只负责 golden 读取、夹具树与 LLM 桩。
 */
final class DocParseRoutes {

    static final String FIXED_NOW = "2026-11-07T08:09:10.123Z";

    private static final String RESOURCE = "/parity/docparse-routes-golden.json";

    /** 二进制夹具（parity/build-binary-fixtures.js 生成）；Node golden 与 Java 测试读的是同一份字节。 */
    private static final String BIN_FIXTURES = "/fixtures/";

    private static JsonNode golden;

    private DocParseRoutes() {
    }

    // ── golden 装载 ──

    static JsonNode golden() {
        if (golden == null) {
            try (InputStream stream = DocParseRoutes.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-docparse.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    static ObjectNode scenario(String name) {
        JsonNode node = golden().path("routes").path(name);
        assertThat(node.isObject()).as("golden.routes.%s 应存在", name).isTrue();
        return (ObjectNode) node;
    }

    static int goldenStatus(String name) {
        return scenario(name).get("status").asInt();
    }

    static String goldenEnvelopeKeys(String name) {
        JsonNode keys = scenario(name).get("envelopeKeys");
        return keys == null || keys.isNull() ? null : keys.asText();
    }

    /** 成功响应体（已归一）；golden 未记录时返回 null。 */
    static String goldenData(String name) {
        JsonNode data = scenario(name).get("data");
        if (data == null || data.isNull() || !data.isTextual() || data.asText().isEmpty()) {
            return null;
        }
        return EnhanceRoutes.normalized(Json.read(data.asText()));
    }

    /** 错误体 {@code {code,message}}（已归一）；golden 未记录时返回 null。 */
    static String goldenError(String name) {
        JsonNode error = scenario(name).get("error");
        if (error == null || error.isNull() || !error.isTextual() || error.asText().isEmpty()) {
            return null;
        }
        return EnhanceRoutes.normalized(Json.read(error.asText()));
    }

    /** 响应头（Node 侧按键名排序后记录）；二进制场景才有 {@code Content-Disposition} 等自定义头。 */
    static ObjectNode goldenHeaders(String name) {
        JsonNode headers = scenario(name).get("headers");
        return headers == null || headers.isNull() ? null : (ObjectNode) headers;
    }

    /** 二进制响应的读回结果 {@code [{name, aoa}]}——对拍口径见 {@link XlsxProbe}。 */
    static ArrayNode goldenSheets(String name) {
        JsonNode sheets = scenario(name).path("binary").path("sheets");
        assertThat(sheets.isArray()).as("golden.routes.%s.binary.sheets 应是数组", name).isTrue();
        return (ArrayNode) sheets;
    }

    static int goldenLlmCalls(String name) {
        return scenario(name).get("llmCalls").asInt();
    }

    /**
     * 落盘目录树。golden 里的 {@code after} 存的是 {@code JSON.stringify} 的结果（字符串），
     * 与 {@code ApplyRoutes.goldenAfter} 同口径，要先解析再取 {@code tree}。
     */
    static List<String> goldenTree(String name) {
        JsonNode after = scenario(name).get("after");
        if (after == null || after.isNull()) {
            return null;
        }
        JsonNode tree = (after.isTextual() ? Json.read(after.asText()) : after).get("tree");
        if (tree == null || tree.isNull()) {
            return null;
        }
        List<String> names = new ArrayList<>();
        tree.forEach(item -> names.add(item.asText()));
        return EnhanceRoutes.normalizeTree(names);
    }

    // ── 二进制夹具 ──

    static byte[] fixtureBytes(String name) {
        InputStream stream = DocParseRoutes.class.getResourceAsStream(BIN_FIXTURES + name);
        assertThat(stream).as("%s%s 应由 parity/build-binary-fixtures.js 生成", BIN_FIXTURES, name).isNotNull();
        try (InputStream opened = stream) {
            return opened.readAllBytes();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** {@code POST /parse-document} 的二进制请求体：{@code {fileName, base64}}，与 dump 脚本的 G 段同形。 */
    static ObjectNode fixtureBody(String name) {
        ObjectNode body = Json.obj();
        body.put("fileName", name);
        body.put("base64", Base64.getEncoder().encodeToString(fixtureBytes(name)));
        return body;
    }

    // ── 服务装配 ──

    /**
     * 一套可直接调用端点方法的服务、它的目录树，以及可逐场景设定的 LLM 桩。
     *
     * <p>{@link #controller()} 给出真实的 {@code OrgGraphController}：源表导出这类端点的契约
     * 一半在<b>响应头</b>里（{@code Content-Disposition} 的 RFC 5987 文件名、{@code X-Source-*}），
     * 只测服务层就漏掉了编码那一段。
     */
    record Harness(OrgGraphService orgGraph, QualityPipelineService quality, AssetStore assetStore,
                   DataPaths paths, DocumentParseService documents, StubLlm llm, DeployService deploy) {

        AssetDefinition asset(String assetId) {
            return orgGraph.resolve(assetId);
        }

        Path assetDir(String assetId) {
            return paths.assetStorageDir(assetId);
        }

        OrgGraphController controller() {
            AssetContentService content =
                    new AssetContentService(new AssetRegistryStore(paths), assetStore);
            return new OrgGraphController(orgGraph, quality, content, documents, deploy, null, null);
        }
    }

    /** 默认装配：不注册任何二进制解码适配器（宿主没提供 POI/PDFBox 时的形态）。 */
    static Harness harness(Path dataDir) throws IOException {
        return harness(dataDir, List.of());
    }

    /**
     * 装上三个默认二进制适配器的装配：宿主引了 POI 与 PDFBox 时的形态。
     *
     * <p>直接 new 而不是走 {@code PoiDocumentExtractorConfiguration}——那是 Spring 的条件装配，
     * 测试要的是「适配器就位后路由面的行为」，条件本身另由配置类的语义保证。
     */
    static Harness binaryHarness(Path dataDir) throws IOException {
        return harness(dataDir, List.of(
                new PoiXlsxTextExtractor(), new PoiDocxTextExtractor(), new PdfBoxTextExtractor()));
    }

    static Harness harness(Path dataDir, List<DocumentTextExtractor> extractors) throws IOException {
        EnhanceRoutes.Harness base = EnhanceRoutes.harness(dataDir, DocParseRoutes::buildFixtureTree);
        StubLlm llm = new StubLlm();
        DocumentParseService documents = new DocumentParseService(base.assetStore(), llm,
                new DocumentTextExtractors(extractors), new SimpleXlsxWriter());
        // 部署侧与本批端点无关，给一套「什么都没配」的只读装配即可（控制器构造需要它）
        DeployService deploy = new DeployService(new DeployTargets(base.properties().getDeploy()),
                new DeployProgressRegistry());
        return new Harness(base.orgGraph(), base.quality(), base.assetStore(), base.paths(), documents, llm,
                deploy);
    }

    /**
     * LLM 桩：与 dump 脚本换掉 {@code tools/llm-client.js} 的那份同构——
     * 记录 {@code {prompt, system, maxTokens}}，回包由 {@link #reply} 决定，
     * {@link #fail} 为真时 reject（触发相关性评估的 fail-open 分支）。
     */
    static final class StubLlm implements LlmClient {

        private static final LlmRoute ROUTE =
                new LlmRoute("fake.local", "/v1/chat", "fake", "fake-model", "fake");

        final List<Call> calls = new ArrayList<>();
        String reply;
        boolean fail;

        record Call(String prompt, String system, int maxTokens) {
        }

        void reset(boolean failing, String response) {
            calls.clear();
            fail = failing;
            reply = response;
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public LlmRoute route() {
            return ROUTE;
        }

        @Override
        public String chat(String prompt, String system, Options options) {
            calls.add(new Call(prompt, system, options.maxTokensOr(DEFAULT_MAX_TOKENS)));
            if (fail) {
                throw new IllegalStateException("LLM_FAILED");
            }
            return reply;
        }
    }

    // ── 夹具树 ──

    /** {@code parity/dump-docparse.js} 的 {@code buildFixtureTree}：三个资产、三种数据完整度。 */
    static void buildFixtureTree(DataPaths paths, AssetRegistryStore registry) throws IOException {
        for (String assetId : List.of("asset-a", "asset-b", "asset-c")) {
            Files.createDirectories(paths.assetStorageDir(assetId));
            Files.writeString(paths.assetTemplate(assetId), EnhanceRoutes.templateFixture(), StandardCharsets.UTF_8);
        }
        ObjectNode model = SourceModel.normalize(conflictModel());
        EnhanceRoutes.writeJson(paths.draft("asset-a"), leafDoc("余额查询"));
        EnhanceRoutes.writeJson(paths.draftSourceModel("asset-a"), model);
        EnhanceRoutes.writeJson(paths.manifest("asset-a"), manifest());
        EnhanceRoutes.writeJson(paths.versionFile("asset-a", "org-graph-v1"), leafDoc("余额查询"));
        EnhanceRoutes.writeJson(paths.versionFile("asset-a", "org-graph-v2"), leafDoc("余额查询"));
        // v1 刻意不带源表快照（发布早于 SourceModel 落盘的历史版本）→ 404 SOURCE_MODEL_NOT_FOUND
        EnhanceRoutes.writeJson(paths.versionSourceModel("asset-a", "org-graph-v2"), model);
        // asset-b 只有模板（无草稿、无源表 → 导出 404）
        // asset-c 有草稿文档但没有源表 → 导出走 graph-backfill 反推
        EnhanceRoutes.writeJson(paths.draft("asset-c"), leafDoc("余额查询"));

        ObjectNode store = Json.obj();
        ArrayNode assets = Json.arr();
        assets.add(EnhanceRoutes.record("asset-a", "甲资产", "解析夹具", "2026-01-01T00:00:00.000Z"));
        assets.add(EnhanceRoutes.record("asset-b", "乙资产", "无数据", "2026-01-02T00:00:00.000Z"));
        assets.add(EnhanceRoutes.record("asset-c", "丙资产", "仅草稿", "2026-01-03T00:00:00.000Z"));
        store.set("assets", assets);
        store.set("builtinMeta", Json.obj());
        registry.saveRegistry(store);
    }

    private static ObjectNode manifest() {
        ObjectNode manifest = Json.obj();
        manifest.put("asset_id", "asset-a");
        manifest.put("active_version", "org-graph-v2");
        ArrayNode versions = Json.arr();
        versions.add(version("org-graph-v1", "2026-09-01T01:00:00.000Z", "初版"));
        versions.add(version("org-graph-v2", "2026-09-02T02:00:00.000Z", "第二版"));
        manifest.set("versions", versions);
        manifest.set("rollbacks", Json.arr());
        manifest.set("auditLog", Json.arr());
        return manifest;
    }

    private static ObjectNode version(String version, String publishedAt, String note) {
        ObjectNode entry = Json.obj();
        entry.put("version", version);
        entry.put("file", version + ".json");
        entry.put("published_at", publishedAt);
        entry.put("note", note);
        ObjectNode stats = Json.obj();
        stats.put("nodes", 1);
        stats.put("edges", 0);
        entry.set("stats", stats);
        return entry;
    }

    /** dump 脚本的 {@code leafDoc(title)}：单叶子节点文档，键序与取值逐字段照抄。 */
    static ObjectNode leafDoc(String title) {
        ObjectNode properties = Json.obj();
        properties.put("title", title);
        properties.put("func_id", "10001");
        properties.put("node_role", "leaf");
        properties.put("menu", "手机银行>账户>" + title);
        ArrayNode scopeIn = Json.arr();
        scopeIn.add("手机银行");
        scopeIn.add("账户");
        properties.set("scope_in", scopeIn);

        ObjectNode provenance = Json.obj();
        provenance.put("source", "tabular");
        provenance.put("sourceDoc", "fixture.xlsx");
        provenance.put("funcId", "10001");
        provenance.put("parentFuncId", "10000");
        provenance.put("rowNumber", 3);
        provenance.put("generatedAt", FIXED_NOW);
        provenance.put("mode", "id-tree");

        ObjectNode node = Json.obj();
        node.put("id", "LEAF:fixture");
        node.put("type", "LEAF");
        node.set("properties", properties);
        node.set("provenance", provenance);
        node.put("confidence", 1);
        node.put("review_status", "approved");

        ObjectNode metadata = Json.obj();
        metadata.put("source", "tabular:id-tree");
        metadata.put("sourceFileName", "fixture.xlsx");
        metadata.put("generated_at", FIXED_NOW);

        ObjectNode document = Json.obj();
        document.put("document_id", "fixture");
        document.put("document_version", "1.0.0");
        ArrayNode nodes = Json.arr();
        nodes.add(node);
        document.set("nodes", nodes);
        document.set("edges", Json.arr());
        document.set("metadata", metadata);
        return document;
    }

    // ── 输入夹具（与 dump-docparse.js 的 modelRow / buildModel / conflictModel 同构）──

    static ObjectNode row(int rowNumber, String funcId, String parentId, String name) {
        ObjectNode row = Json.obj();
        row.put("rowNumber", rowNumber);
        row.put("funcId", funcId);
        row.put("parentId", parentId);
        row.put("name", name);
        row.put("path", "");
        row.put("description", "");
        for (String key : new String[]{"keywords", "termSets", "aliases", "negatives", "capabilityRefs",
                "sameIds", "samePaths", "confusedIds", "confusedPaths", "confusedNotes"}) {
            row.set(key, Json.arr());
        }
        row.put("jumpParam", "");
        row.putNull("intentFlag");
        row.put("level", "");
        row.put("rowStatus", "valid");
        return row;
    }

    private static void list(ObjectNode row, String key, String... values) {
        ArrayNode array = Json.arr();
        for (String value : values) {
            array.add(value);
        }
        row.set(key, array);
    }

    /**
     * dump 脚本的 {@code conflictModel()}。
     *
     * <p>与 {@code ApplyRoutes.conflictModel()} <b>不是同一张表</b>：这份 10003 行的
     * {@code intentFlag} 是 {@code false} 且带 {@code level:'3'}，10002 行带
     * {@code confusedIds} / {@code confusedNotes}。值差一处，{@code X-Source-Digest}
     * 与导出 AOA 就都会分叉。
     */
    static ObjectNode conflictModel() {
        ArrayNode rows = Json.arr();
        ObjectNode root = row(1, "00000", "", "手机银行");
        root.put("path", "手机银行");
        rows.add(root);
        ObjectNode account = row(2, "10000", "00000", "账户");
        account.put("path", "手机银行>账户");
        rows.add(account);
        ObjectNode balance = row(3, "10001", "10000", "余额查询");
        balance.put("path", "手机银行>账户>余额查询");
        balance.put("description", "查询账户余额");
        list(balance, "aliases", "查余额", "怎么转账");
        list(balance, "keywords", "余额");
        list(balance, "termSets", "余额查询");
        list(balance, "negatives", "怎么转账");
        balance.put("intentFlag", true);
        list(balance, "capabilityRefs", "CAP001");
        balance.put("jumpParam", "accountId=1");
        rows.add(balance);
        ObjectNode detail = row(4, "10002", "10000", "明细查询");
        detail.put("path", "手机银行>账户>明细查询");
        detail.put("description", "查询交易明细");
        list(detail, "aliases", "查余额");
        detail.put("intentFlag", true);
        list(detail, "confusedIds", "10001");
        list(detail, "confusedNotes", "余额与明细口径不同");
        rows.add(detail);
        ObjectNode transfer = row(5, "10003", "10000", "转账汇款");
        transfer.put("path", "手机银行>账户>转账汇款");
        transfer.put("description", "办理转账");
        list(transfer, "aliases", "转账");
        list(transfer, "negatives", "转账", "不要转账");
        transfer.put("intentFlag", false);
        transfer.put("level", "3");
        rows.add(transfer);

        ObjectNode model = Json.obj();
        model.put("schema", 1);
        ArrayNode headers = Json.arr();
        headers.add("功能ID");
        headers.add("功能名称");
        headers.add("上级功能ID");
        model.set("headers", headers);
        model.set("rows", rows);
        return model;
    }

    /** 分诊场景的正文：40 行同构说明文字（超过 50 字符、非乱码，必然走到相关性评估）。 */
    static String triageText() {
        StringBuilder text = new StringBuilder();
        for (int index = 0; index < 40; index += 1) {
            if (index > 0) {
                text.append('\n');
            }
            text.append("第 ").append(index + 1).append(" 条业务功能说明：余额查询与明细查询的区别");
        }
        return text.toString();
    }

    /** dump 脚本的 {@code triageSheets}：一张能匹配上模板的表 + 一张无关表。 */
    static ArrayNode triageSheets() {
        ArrayNode sheets = Json.arr();
        ObjectNode first = Json.obj();
        first.put("name", "功能树");
        first.set("headers", headerList("功能ID", "功能名称", "上级功能ID", "业务功能说明/描述"));
        first.put("rows", 12);
        sheets.add(first);
        ObjectNode second = Json.obj();
        second.put("name", "无关表");
        second.set("headers", headerList("甲", "乙"));
        second.put("rows", 3);
        sheets.add(second);
        return sheets;
    }

    static ArrayNode headerList(String... values) {
        ArrayNode headers = Json.arr();
        for (String value : values) {
            headers.add(value);
        }
        return headers;
    }
}

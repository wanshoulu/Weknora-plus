package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.model.GraphDigests;
import com.graphbuilder.core.quality.QualityScanCache;
import com.graphbuilder.core.quality.QualitySemantic;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.store.AssetDefinition;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.store.DataPaths;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code POST /api/org-graph/quality/scan} 与 {@code /quality/ignores} 的响应契约，
 * 与 Node 侧 {@code tests/quality-pipeline-routes.test.js} 同源（该文件里不依赖 LLM、
 * 不依赖增强/审核流水线的部分）。
 *
 * <p>前端「质量面板」直接消费这份响应：分页是**服务端**分页（{@code totalFindings / returned /
 * offset / limit / hasMore / nextOffset}），翻页不得错位；{@code filters} 原样回显；
 * {@code rules} 是完整规则清单（含 LLM 规则，前端据此显示「语义规则未启用」）。
 *
 * <p>所有 golden 均为 Node 版路由在同一组夹具上的实跑输出，重算方式见 docs/03-parity-testing.md §3。
 *
 * <p>LLM 语义规则（R01–R04 的语义追加项）、扫描结果缓存与落盘都已接入：模型通过
 * {@link QualitySemantic.LlmCall} 注入，测试全程不联网。
 *
 * <p>已知差异（docs/01-module-mapping.md §6）：无源表时 Node 会按文档反推
 * （{@code modelSource=derived}），Java 侧为 {@code none}——两者的 finding 与评分一致，
 * 因为反推出的源表不产生源表层 finding，源表层同样被跳过。
 */
@DisplayName("质检路由：/quality/scan 分页筛选 + /quality/ignores 往返")
class QualityScanEndpointTest {

    private static final String ASSET_ID = "gate-fixture";

    /** 夹具文档 + 源表 A 的扫描 golden（Node 实跑）。 */
    private static final String MODEL_A_DIGEST =
            "sha256:f9bd91bea9ac5f1d6dad6c661e2884a1383339dc09ac6e42438d7d4e95ea97f1";
    private static final String PENDING_DIGEST =
            "sha256:f66d6f6fe7fea5d9d9bd5b0cc715790bd4b4a2a03316cfc4c17b1b353b3be594";
    private static final String SEMANTIC_DIGEST =
            "sha256:68292537bb4f7c86c697c5d2a34ac022d46c691fb75aca351a7ac17f61cdcd11";
    private static final String SUMMARY = "{\"findingCount\":5,\"errorCount\":5,\"warningCount\":0,"
            + "\"infoCount\":0,\"enhancedCount\":1,\"byLayer\":{\"source\":0,\"graph\":5},"
            + "\"byCategory\":{\"structure\":5},\"byRule\":{\"G01\":4,\"G02\":1},"
            + "\"ignoredCount\":0,\"ignoredByRule\":{},\"findingIgnoredCount\":0}";
    private static final String LAYERS = "{\"source\":{\"skipped\":false,\"findingCount\":0,\"errorCount\":0,"
            + "\"warningCount\":0,\"infoCount\":0,\"ruleCounts\":{},\"reason\":\"NO_SOURCE_MODEL\"},"
            + "\"graph\":{\"skipped\":false,\"findingCount\":5,\"errorCount\":5,\"warningCount\":0,"
            + "\"infoCount\":0,\"ruleCounts\":{\"G01\":4,\"G02\":1},\"reason\":\"NO_DOCUMENT\"}}";
    private static final String METRICS = "{\"nodeCount\":2,\"edgeCount\":1,\"components\":1,"
            + "\"largestRatio\":1,\"edgeNodeRatio\":0.5,\"orphanRatio\":0}";
    private static final List<String> FINDING_IDS = List.of(
            "qf-2f62e7f93dc5a161", "qf-6ef0749915fd36b4", "qf-d224a92abc7b8c15",
            "qf-e46c9193602f70cd", "qf-9c37ebb18fc5e865");
    /** 响应键序：报告体（含 findings 原位替换）+ 分页 + 回显 + 规则 + 豁免 + 来源标注。 */
    private static final List<String> RESPONSE_KEYS = List.of(
            "schema", "scanId", "assetId", "scope", "generatedAt", "sourceDigest", "modelSource",
            "modelDerived", "pendingDigest", "semanticDigest", "incremental", "layers", "summary",
            "findings", "metrics", "score", "ignores", "changes", "totalFindings", "returned",
            "offset", "limit", "hasMore", "nextOffset", "filters", "rules", "ignoreStore",
            "cacheHit", "semantic");
    /** Node: {@code qualityRules.listRules()} 的第 1 条（R01）与第 5 条（G01，enhance 为 null）。 */
    private static final String RULE_R01 = "{\"layer\":\"source\",\"enabled\":true,\"engine\":\"llm\","
            + "\"subject\":\"description\",\"blocking\":false,"
            + "\"score\":{\"dimension\":\"semantic\",\"per\":3,\"cap\":6,\"graded\":false},"
            + "\"id\":\"R01\",\"code\":\"SOURCE_DESC_PROFILE_MISMATCH\",\"category\":\"semantic\","
            + "\"severity\":\"warning\",\"title\":\"描述与别名/词组语义不一致\",\"target\":\"row\","
            + "\"rescan\":\"always\",\"enhance\":[{\"task\":\"recall_align\",\"label\":\"召回素材对齐\","
            + "\"field\":\"aliases\",\"auto\":true,\"mode\":\"\","
            + "\"suggestion\":\"描述视为人工确认的权威口径：对齐别名与词组，删除或改写与描述冲突的说法。\"}],"
            + "\"description\":\"功能描述的核心语义与别名/关键词/词组明显冲突（例如描述是查余额，别名却全是转账）。\","
            + "\"suggestion\":\"以人工确认的描述为准，优化与该描述语义不一致的别名与词组。\"}";
    private static final String RULE_G01 = "{\"layer\":\"graph\",\"enabled\":true,"
            + "\"engine\":\"deterministic\",\"subject\":\"structure\",\"blocking\":true,"
            + "\"score\":{\"dimension\":\"structure\",\"per\":10,\"cap\":10,\"graded\":true},"
            + "\"id\":\"G01\",\"code\":\"GRAPH_TEMPLATE_SCHEMA\",\"category\":\"structure\","
            + "\"severity\":\"error\",\"title\":\"模板 schema 校验未通过\",\"target\":\"node\","
            + "\"rescan\":\"target\",\"enhance\":null,"
            + "\"description\":\"节点/边字段不满足模板字段定义（类型/枚举/必填）。\","
            + "\"suggestion\":\"按模板字段定义修正对应属性。\"}";

    /** 语义夹具（与 core 的 QualitySemanticTest 同一份）在四条规则上各产出一条 finding。 */
    private static final Map<String, String> SEMANTIC_REPLIES = Map.of(
            "R01", "```json\n{\"issues\":[{\"index\":1,\"reason\":\"描述与别名冲突\","
                    + "\"suggestion\":\"统一口径\"}]}\n```",
            "R02", "{\"issues\":[{\"index\":0,\"conflicts\":[{\"negative\":\"怎么转账\","
                    + "\"alias\":\"查余额\",\"reason\":\"语义等价\"}],\"reason\":\"负例与别名语义等价\","
                    + "\"suggestion\":\"保留别名\"}]}",
            "R03", "{\"issues\":[{\"index\":0,\"conflict\":true,\"reason\":\"两者高度相似\","
                    + "\"suggestion\":\"按边界区分\"}]}",
            "R04", "{\"issues\":[{\"index\":0,\"conflict\":true,\"reason\":\"别名互相抢占\","
                    + "\"suggestion\":\"按边界区分\"}]}");

    /** 无可用模型路由时，四条语义规则各判一次 empty（夹具源表只有一行、没有描述与别名）。 */
    private static final String SEMANTIC_NO_LLM = "{\"llmAvailable\":false,\"promptVersion\":\"v4\","
            + "\"rules\":[{\"ruleId\":\"R01\",\"status\":\"empty\",\"count\":0,\"digest\":\"\","
            + "\"truncated\":false,\"error\":null},{\"ruleId\":\"R02\",\"status\":\"empty\","
            + "\"count\":0,\"digest\":\"\",\"truncated\":false,\"error\":null},"
            + "{\"ruleId\":\"R03\",\"status\":\"empty\",\"count\":0,\"digest\":\"\","
            + "\"truncated\":false,\"error\":null},{\"ruleId\":\"R04\",\"status\":\"empty\","
            + "\"count\":0,\"digest\":\"\",\"truncated\":false,\"error\":null}]}";

    @TempDir
    Path dataDir;

    private GraphBuilderProperties properties;
    private DataPaths paths;
    private AssetStore assetStore;
    private QualityPipelineService quality;
    private AssetDefinition asset;

    @BeforeEach
    void setUp() throws IOException {
        properties = new GraphBuilderProperties();
        properties.setDataDir(dataDir);
        paths = new DataPaths(properties);
        assetStore = new AssetStore(paths, properties);
        QualityScanCache.clear();
        quality = new QualityPipelineService(assetStore, null);
        ObjectNode record = Json.obj();
        record.put("assetId", ASSET_ID);
        record.put("name", "门禁夹具");
        asset = new AssetDefinition(ASSET_ID, "门禁夹具", "", "2026-01-01T00:00:00.000Z",
                paths.assetStorageDir(ASSET_ID), paths.manifest(ASSET_ID), paths.draft(ASSET_ID),
                paths.assetTemplate(ASSET_ID), record);
        Files.createDirectories(asset.storageDir().resolve("drafts"));
        Files.writeString(asset.templatePath(), templateFixture(), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("响应体与 Node 路由逐字段一致：键序、摘要、分层、评分、规则清单、来源标注")
    void scanEndpointMatchesNodeRouteGolden() {
        ObjectNode body = scanBody(2000);
        body.set("model", sourceModel("功能1"));

        ObjectNode response = quality.scanEndpoint(asset, body);

        assertThat(keys(response)).containsExactlyElementsOf(RESPONSE_KEYS);
        assertThat(response.get("schema").asInt()).isEqualTo(1);
        assertThat(response.get("scanId").asText()).startsWith("qs-");
        assertThat(response.get("assetId").asText()).isEqualTo(ASSET_ID);
        assertThat(response.get("scope").asText()).isEqualTo("draft");
        assertThat(response.get("sourceDigest").asText()).isEqualTo(MODEL_A_DIGEST);
        assertThat(response.get("pendingDigest").asText()).isEqualTo(PENDING_DIGEST);
        assertThat(response.get("semanticDigest").asText()).isEqualTo(SEMANTIC_DIGEST);
        assertThat(response.get("modelSource").asText()).isEqualTo("request");
        assertThat(response.get("modelDerived").asBoolean()).isFalse();
        assertThat(Json.write(response.get("incremental")))
                .isEqualTo("{\"enabled\":false,\"changed\":0,\"reused\":0}");
        assertThat(Json.write(response.get("layers"))).isEqualTo(LAYERS);
        assertThat(Json.write(response.get("summary"))).isEqualTo(SUMMARY);
        assertThat(Json.write(response.get("metrics"))).isEqualTo(METRICS);
        assertThat(response.get("changes").isNull()).isTrue();
        assertThat(findingIds(response)).containsExactlyElementsOf(FINDING_IDS);
        assertThat(response.path("score").get("overall").asInt()).isEqualTo(63);
        assertThat(response.path("score").get("grade").asText()).isEqualTo("D");
        assertThat(response.path("score").get("blocking").asBoolean()).isTrue();
        assertThat(response.path("score").get("rulesVersion").asText()).isEqualTo("2026-10-29.1");
        assertThat(Json.write(response.get("ignores"))).isEqualTo("{\"ruleIds\":[],\"findingIds\":[],"
                + "\"ignoredCount\":0,\"ignoredByRule\":{},\"findingIgnoredCount\":0,\"staleFindingIds\":[]}");
        // 分页与回显
        assertThat(Json.write(pagination(response))).isEqualTo("{\"totalFindings\":5,\"returned\":5,"
                + "\"offset\":0,\"limit\":2000,\"hasMore\":false}");
        assertThat(response.get("nextOffset").isNull()).isTrue();
        assertThat(Json.write(response.get("filters"))).isEqualTo("{}");
        // 规则清单：6 条（含 4 条 LLM/混合规则），键序与 enhance=null 口径都对齐 Node
        ArrayNode rules = (ArrayNode) response.get("rules");
        assertThat(rules).hasSize(6);
        assertThat(ids(rules)).containsExactly("R01", "R02", "R03", "R04", "G01", "G02");
        assertThat(Json.write(rules.get(0))).isEqualTo(RULE_R01);
        assertThat(Json.write(rules.get(4))).isEqualTo(RULE_G01);
        assertThat(Json.write(response.get("ignoreStore")))
                .isEqualTo("{\"schema\":2,\"updatedAt\":\"\",\"entries\":[],\"audit\":[]}");
        // 没有可用模型路由：cacheHit=false 落在响应最后，semantic 回传「四条规则都没判定项」
        assertThat(response.get("cacheHit").asBoolean()).isFalse();
        assertThat(keys(response)).endsWith("ignoreStore", "cacheHit", "semantic");
        assertThat(Json.write(response.get("semantic"))).isEqualTo(SEMANTIC_NO_LLM);
    }

    @Test
    @DisplayName("服务端分页：切片与全量排序一致，翻页不错位，越界返回空页")
    void scanEndpointPaginatesServerSide() {
        ObjectNode full = scan(sourceModel("功能1"), 0, 2000);
        assertThat(full.get("totalFindings").asInt()).isEqualTo(5);

        ObjectNode first = scan(sourceModel("功能1"), 0, 2);
        assertThat(findingIds(first)).containsExactly(FINDING_IDS.get(0), FINDING_IDS.get(1));
        assertThat(Json.write(pagination(first)))
                .isEqualTo("{\"totalFindings\":5,\"returned\":2,\"offset\":0,\"limit\":2,\"hasMore\":true}");
        assertThat(first.get("nextOffset").asInt()).isEqualTo(2);

        ObjectNode second = scan(sourceModel("功能1"), 2, 2);
        assertThat(findingIds(second))
                .containsExactly(FINDING_IDS.get(2), FINDING_IDS.get(3))
                .containsExactlyElementsOf(findingIds(full).subList(2, 4));
        assertThat(second.get("offset").asInt()).isEqualTo(2);
        assertThat(second.get("nextOffset").asInt()).isEqualTo(4);

        ObjectNode last = scan(sourceModel("功能1"), 3, 2);
        assertThat(findingIds(last)).containsExactly(FINDING_IDS.get(3), FINDING_IDS.get(4));
        assertThat(last.get("hasMore").asBoolean()).isFalse();
        assertThat(last.get("nextOffset").isNull()).isTrue();

        ObjectNode beyond = scan(sourceModel("功能1"), 99, 2);
        assertThat(beyond.get("findings")).isEmpty();
        assertThat(beyond.get("hasMore").asBoolean()).isFalse();
        assertThat(beyond.get("totalFindings").asInt()).isEqualTo(5);
        assertThat(beyond.get("nextOffset").isNull()).isTrue();

        // limit 归一化：默认 500，上限 2000，下限 1
        assertThat(scan(sourceModel("功能1"), 0, 99999).get("limit").asInt()).isEqualTo(2000);
        assertThat(scan(sourceModel("功能1"), 0, 0).get("limit").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("筛选：layer / severity / ruleId（字符串或数组）/ keyword，totalFindings 随筛选变化")
    void scanEndpointAppliesFiltersAndEchoesThem() {
        ObjectNode model = sourceModel("功能1");

        assertThat(total(scanFiltered(model, filters("severity", text("error"))))).isEqualTo(5);
        assertThat(total(scanFiltered(model, filters("severity", text("warning"))))).isZero();
        assertThat(findingIds(scanFiltered(model, filters("ruleId", text("G01")))))
                .containsExactlyElementsOf(FINDING_IDS.subList(0, 4));
        assertThat(findingIds(scanFiltered(model, filters("ruleId", array("G02")))))
                .containsExactly(FINDING_IDS.get(4));
        assertThat(total(scanFiltered(model, filters("layer", text("graph"))))).isEqualTo(5);
        assertThat(total(scanFiltered(model, filters("layer", text("source"))))).isZero();
        assertThat(total(scanFiltered(model, filters("severity", array("error", "warning"))))).isEqualTo(5);
        // keyword 命中 title + message + code 拼接串（大小写不敏感）
        assertThat(findingIds(scanFiltered(model, filters("keyword", text("scope_in")))))
                .containsExactly(FINDING_IDS.get(0));
        assertThat(total(scanFiltered(model, filters("keyword", text("GRAPH_STRUCTURAL"))))).isEqualTo(1);
        assertThat(total(scanFiltered(model, filters("keyword", text("nomatch"))))).isZero();
        // filters 原样回显（含数组形态），前端受控组件据此还原筛选态
        assertThat(Json.write(scanFiltered(model, filters("ruleId", array("G02"))).get("filters")))
                .isEqualTo("{\"ruleId\":[\"G02\"]}");
        assertThat(Json.write(scanFiltered(model, filters("keyword", text("scope_in"))).get("filters")))
                .isEqualTo("{\"keyword\":\"scope_in\"}");
    }

    @Test
    @DisplayName("已发布版本不参与质检：scope=version 直接 400 QUALITY_DRAFT_ONLY")
    void scanEndpointRejectsVersionScope() {
        ObjectNode body = scanBody(2000);
        body.put("scope", "version");
        body.put("version", "org-graph-v1");

        assertThatThrownBy(() -> quality.scanEndpoint(asset, body))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_QUALITY_DRAFT_ONLY");
                    assertThat(error.statusCode()).isEqualTo(400);
                    assertThat(error.getMessage())
                            .isEqualTo("质检与增强只针对草稿：已发布版本请先「回滚为草稿」（覆盖草稿）再处理");
                });
    }

    @Test
    @DisplayName("scope 判定是 === 且不 trim：\" version\" 与非字符串都落回草稿分支")
    void scanEndpointScopeCheckIsStrict() throws IOException {
        Files.writeString(paths.draft(ASSET_ID), Json.writePretty(p4Document(null)), StandardCharsets.UTF_8);
        ObjectNode body = scanBody(2000);
        body.set("model", sourceModel("功能1"));
        body.put("scope", " version");

        // Node: if (opts.scope === 'version') fail(...)——带空格的串不是 'version'，照常质检
        assertThat(quality.scanEndpoint(asset, body).get("scope").asText()).isEqualTo("draft");

        body.put("scope", 1);
        assertThat(quality.scanEndpoint(asset, body).get("scope").asText()).isEqualTo("draft");
    }

    @Test
    @DisplayName("不带 document 时回落当前草稿；草稿与源表都没有则 404 QUALITY_NO_DATA")
    void scanEndpointFallsBackToDraftThenReportsNoData() throws IOException {
        assertThatThrownBy(() -> quality.scanEndpoint(asset, Json.obj()))
                .isInstanceOfSatisfying(GraphBuilderException.class, error -> {
                    assertThat(error.code()).isEqualTo("ORG_GRAPH_QUALITY_NO_DATA");
                    assertThat(error.statusCode()).isEqualTo(404);
                });

        Files.writeString(paths.draft(ASSET_ID), Json.writePretty(p4Document(null)), StandardCharsets.UTF_8);
        ObjectNode response = quality.scanEndpoint(asset, Json.obj());

        assertThat(response.get("assetId").asText()).isEqualTo(ASSET_ID);
        assertThat(findingIds(response)).containsExactlyElementsOf(FINDING_IDS.subList(0, 4));
        assertThat(response.path("summary").get("errorCount").asInt()).isEqualTo(4);
        assertThat(Json.write(response.path("summary").get("byRule"))).isEqualTo("{\"G01\":4}");
        assertThat(response.path("score").get("overall").asInt()).isEqualTo(38);
        assertThat(response.path("score").get("grade").asText()).isEqualTo("F");
        assertThat(Json.write(response.path("score").get("skipped"))).isEqualTo("[\"source\"]");
        // 只有带 nodes 数组的 document 才算「调用方自带文档」，否则一律回落草稿
        ObjectNode broken = Json.obj();
        broken.set("document", Json.obj());
        assertThat(findingIds(quality.scanEndpoint(asset, broken)))
                .containsExactlyElementsOf(FINDING_IDS.subList(0, 4));
    }

    @Test
    @DisplayName("规则级豁免：G01 整条豁免后只剩 G02，总分不下降，撤销即恢复")
    void ruleIgnoreRoundTripKeepsScoreFromDropping() {
        ObjectNode model = sourceModel("功能1");
        ObjectNode base = scan(model, 0, 2000);
        int baseOverall = base.path("score").get("overall").asInt();

        ObjectNode added = quality.updateIgnores(asset, ignoreBody("add", "rule", "g01", null));
        assertThat(keys(added)).containsExactly("action", "kind", "entry", "store", "active",
                "activeRuleIds", "activeFindingIds");
        assertThat(added.get("action").asText()).isEqualTo("added");
        assertThat(added.get("kind").asText()).isEqualTo("rule");
        assertThat(Json.write(added.get("activeRuleIds"))).isEqualTo("[\"G01\"]");
        assertThat(Json.write(added.get("activeFindingIds"))).isEqualTo("[]");
        assertThat(keys(added.get("entry"))).containsExactly("kind", "ruleId", "code", "reason", "note",
                "operator", "createdAt", "expiresAt");
        assertThat(added.path("entry").get("ruleId").asText()).isEqualTo("G01");
        assertThat(added.path("entry").get("operator").asText()).isEqualTo("测试");
        assertThat(Json.write(added.path("active").get("entries"))).contains("\"active\":true");

        ObjectNode ignored = scan(model, 0, 2000);
        assertThat(findingIds(ignored)).containsExactly(FINDING_IDS.get(4));
        assertThat(ignored.get("totalFindings").asInt()).isEqualTo(1);
        assertThat(Json.write(ignored.get("summary"))).isEqualTo("{\"findingCount\":1,\"errorCount\":1,"
                + "\"warningCount\":0,\"infoCount\":0,\"enhancedCount\":1,"
                + "\"byLayer\":{\"source\":0,\"graph\":1},\"byCategory\":{\"structure\":1},"
                + "\"byRule\":{\"G02\":1},\"ignoredCount\":4,\"ignoredByRule\":{\"G01\":4},"
                + "\"findingIgnoredCount\":0}");
        assertThat(ignored.path("score").get("overall").asInt()).isGreaterThanOrEqualTo(baseOverall);
        assertThat(ignored.path("score").get("grade").asText()).isEqualTo("D");
        // 豁免存储随响应回传：审计流水是规范化后的统一形状
        ObjectNode store = (ObjectNode) ignored.get("ignoreStore");
        assertThat(keys(store)).containsExactly("schema", "updatedAt", "entries", "audit");
        assertThat(store.get("entries")).hasSize(1);
        assertThat(store.path("audit").get(0).get("action").asText()).isEqualTo("ignore.rule.added");
        assertThat(keys(store.path("audit").get(0))).containsExactly("at", "action", "kind", "ruleId",
                "findingId", "code", "target", "message", "reason", "note", "operator", "expiresAt");

        ObjectNode removed = quality.updateIgnores(asset, ignoreBody("remove", "rule", "G01", null));
        assertThat(removed.get("action").asText()).isEqualTo("removed");
        assertThat(Json.write(removed.get("activeRuleIds"))).isEqualTo("[]");
        assertThat(actions(removed.path("store").get("audit")))
                .containsExactly("ignore.rule.added", "ignore.rule.removed");
        assertThat(findingIds(scan(model, 0, 2000))).containsExactlyElementsOf(FINDING_IDS);
    }

    @Test
    @DisplayName("单条 finding 豁免往返：新增 → 生效 → 撤销后 finding 恢复")
    void findingIgnoreRoundTripRestoresFinding() {
        ObjectNode model = sourceModel("功能1");
        ObjectNode target = (ObjectNode) scan(model, 0, 2000).get("findings").get(0);
        assertThat(target.get("id").asText()).isEqualTo(FINDING_IDS.get(0));

        ObjectNode body = ignoreBody("add", "finding", null, target.get("id").asText());
        body.put("ruleId", target.get("ruleId").asText());
        body.set("target", target.get("target").deepCopy());
        body.put("message", target.get("message").asText());
        ObjectNode added = quality.updateIgnores(asset, body);

        assertThat(added.get("kind").asText()).isEqualTo("finding");
        assertThat(Json.write(added.get("activeFindingIds")))
                .isEqualTo("[\"" + FINDING_IDS.get(0) + "\"]");
        assertThat(keys(added.get("entry"))).containsExactly("kind", "findingId", "ruleId", "code",
                "target", "message", "reason", "note", "operator", "createdAt", "expiresAt");
        // target 快照按 TARGET_KEYS 归一化重排：kind, funcId, nodeId
        assertThat(Json.write(added.path("entry").get("target")))
                .isEqualTo("{\"kind\":\"node\",\"funcId\":\"10001\",\"nodeId\":\"n-leaf\"}");
        assertThat(actions(added.path("store").get("audit"))).containsExactly("ignore.finding.added");

        ObjectNode ignored = scan(model, 0, 2000);
        assertThat(findingIds(ignored)).containsExactlyElementsOf(FINDING_IDS.subList(1, 5));
        assertThat(Json.write(ignored.path("ignores").get("staleFindingIds"))).isEqualTo("[]");
        assertThat(ignored.path("summary").get("ignoredCount").asInt()).isEqualTo(1);
        assertThat(ignored.path("summary").get("findingIgnoredCount").asInt()).isEqualTo(1);
        assertThat(Json.write(ignored.path("summary").get("byRule"))).isEqualTo("{\"G01\":3,\"G02\":1}");

        ObjectNode removed = quality.updateIgnores(asset, ignoreBody("remove", "finding", null,
                FINDING_IDS.get(0)));
        assertThat(removed.get("action").asText()).isEqualTo("removed");
        assertThat(Json.write(removed.get("activeFindingIds"))).isEqualTo("[]");
        assertThat(findingIds(scan(model, 0, 2000))).containsExactlyElementsOf(FINDING_IDS);
    }

    @Test
    @DisplayName("GET /quality/ignores：{assetId, store, active, activeRuleIds, activeFindingIds}")
    void listIgnoresShape() {
        ObjectNode response = quality.listIgnores(asset);

        assertThat(keys(response)).containsExactly("assetId", "store", "active", "activeRuleIds",
                "activeFindingIds");
        assertThat(response.get("assetId").asText()).isEqualTo(ASSET_ID);
        assertThat(Json.write(response.get("store")))
                .isEqualTo("{\"schema\":2,\"updatedAt\":\"\",\"entries\":[],\"audit\":[]}");
        assertThat(keys(response.get("active"))).containsExactly("ruleIds", "findingIds", "entries");
        assertThat(Json.write(response.get("activeRuleIds"))).isEqualTo("[]");
        assertThat(Json.write(response.get("activeFindingIds"))).isEqualTo("[]");
    }

    @Test
    @DisplayName("LLM 语义规则：假模型回包并入报告，origin 追加在最后，latest.json 同步落盘")
    void scanEndpointMergesSemanticFindingsAndSavesReport() throws IOException {
        QualityPipelineService withLlm = serviceWithFakeLlm(SEMANTIC_REPLIES);
        ObjectNode body = scanBody(2000);
        body.set("model", semanticModel());
        Path latest = paths.qualityDir(ASSET_ID, "scans").resolve("latest.json");

        ObjectNode response = withLlm.scanEndpoint(asset, body);

        // semantic 块的键序与 Node 的三元组字面量一致，不是 Result 的整体形状
        assertThat(keys(response.get("semantic"))).containsExactly("llmAvailable", "promptVersion", "rules");
        assertThat(response.path("semantic").get("llmAvailable").asBoolean()).isTrue();
        assertThat(response.path("semantic").get("promptVersion").asText()).isEqualTo("v4");
        ArrayNode semanticRules = (ArrayNode) response.path("semantic").get("rules");
        assertThat(semanticRules).hasSize(4);
        semanticRules.forEach(rule -> {
            assertThat(keys(rule)).containsExactly("ruleId", "status", "count", "digest", "truncated", "error");
            assertThat(rule.get("status").asText()).isEqualTo("ran");
            assertThat(rule.get("count").asInt()).isEqualTo(1);
            assertThat(rule.get("digest").asText()).hasSize(40);
            assertThat(rule.get("truncated").asBoolean()).isFalse();
            assertThat(rule.get("error").isNull()).isTrue();
        });

        // 语义项全部 warning、不阻断，且 origin 落在 rescan 之后（Object.assign 追加的结果）
        List<JsonNode> semantic = originOf(response, "semantic");
        List<JsonNode> deterministic = originOf(response, "deterministic");
        assertThat(semantic).hasSize(4);
        assertThat(deterministic).hasSize(5);
        semantic.forEach(finding -> {
            assertThat(keys(finding)).endsWith("rescan", "origin");
            assertThat(finding.get("severity").asText()).isEqualTo("warning");
            assertThat(finding.get("blocking").asBoolean()).isFalse();
            assertThat(finding.get("layer").asText()).isEqualTo("source");
        });
        deterministic.forEach(finding ->
                assertThat(keys(finding).indexOf("origin")).isEqualTo(keys(finding).indexOf("subject") + 1));
        assertThat(response.get("totalFindings").asInt()).isEqualTo(9);
        assertThat(response.path("summary").get("warningCount").asInt()).isEqualTo(4);
        assertThat(response.path("summary").get("errorCount").asInt()).isEqualTo(5);

        // 四条规则各写一份 digest 缓存，第二次不再打模型
        assertThat(listLlmCache()).hasSize(4);

        // 落盘：报告全量（未分页）+ meta 追加在 report 之后、savedAt 最后
        assertThat(Files.exists(latest)).isTrue();
        ObjectNode saved = (ObjectNode) Json.read(latest);
        assertThat(keys(saved)).endsWith("changes", "documentDigest", "savedAt");
        assertThat(saved.has("cacheHit")).isFalse();
        assertThat(saved.get("findings")).hasSize(9);
        assertThat(saved.get("totalFindings")).isNull();
        assertThat(saved.path("documentDigest").asText())
                .isEqualTo(GraphDigests.documentDigest(body.get("document")));
        assertThat(saved.path("modelSource").asText()).isEqualTo("request");
        assertThat(saved.path("modelDerived").asBoolean()).isFalse();
        assertThat(saved.get("savedAt").asText()).matches("\\d{4}-\\d{2}-\\d{2}T.*Z");
    }

    @Test
    @DisplayName("扫描缓存：第二次同输入命中，cacheHit 键从响应末尾移到 changes 之后")
    void scanEndpointReportsCacheHitAndMovesTheKey() throws IOException {
        QualityPipelineService withLlm = serviceWithFakeLlm(SEMANTIC_REPLIES);
        ObjectNode body = scanBody(2000);
        body.set("model", semanticModel());
        Path latest = paths.qualityDir(ASSET_ID, "scans").resolve("latest.json");

        ObjectNode first = withLlm.scanEndpoint(asset, body);
        assertThat(first.get("cacheHit").asBoolean()).isFalse();
        assertThat(keys(first)).endsWith("ignoreStore", "cacheHit", "semantic");
        String firstScanId = first.get("scanId").asText();

        ObjectNode second = withLlm.scanEndpoint(asset, body);
        assertThat(second.get("cacheHit").asBoolean()).isTrue();
        // 命中时 scanQualityCached 已把 cacheHit 追加到报告体末尾，后面再 put 只是原位覆盖
        assertThat(keys(second)).containsSubsequence("changes", "cacheHit", "totalFindings");
        assertThat(second.get("scanId").asText()).isEqualTo(firstScanId);
        assertThat(findingIds(second)).containsExactlyElementsOf(findingIds(first));
        assertThat(Json.write(second.get("summary"))).isEqualTo(Json.write(first.get("summary")));
        // 语义规则第二次全部命中 digest 缓存：不再产生新的模型调用
        assertThat(Json.write(second.path("semantic").get("rules")))
                .isEqualTo(Json.write(first.path("semantic").get("rules")).replace("\"ran\"", "\"cached\""));

        // 命中时落盘的记录同样带上 cacheHit（Node 的 Object.assign 把 meta 追加在它之后）
        ObjectNode saved = (ObjectNode) Json.read(latest);
        assertThat(keys(saved)).endsWith("changes", "cacheHit", "documentDigest", "savedAt");
        assertThat(saved.get("cacheHit").asBoolean()).isTrue();

        // 翻页与筛选不重复写盘：latest.json 内容一字不变
        byte[] savedBefore = Files.readAllBytes(latest);
        ObjectNode paged = scanBody(2);
        paged.put("offset", 2);
        paged.set("model", semanticModel());
        withLlm.scanEndpoint(asset, paged);
        ObjectNode filtered = scanBody(2000);
        filtered.set("model", semanticModel());
        filtered.set("filters", filters("severity", text("error")));
        withLlm.scanEndpoint(asset, filtered);
        assertThat(Files.readAllBytes(latest)).isEqualTo(savedBefore);
    }

    @Test
    @DisplayName("llm=false：跳过语义规则，semantic 为 null，且缓存键与 llm 版分开")
    void scanEndpointSkipsSemanticWhenLlmDisabled() {
        QualityPipelineService withLlm = serviceWithFakeLlm(Map.of(
                "R01", "BOOM", "R02", "BOOM", "R03", "BOOM", "R04", "BOOM"));
        ObjectNode body = scanBody(2000);
        body.set("model", semanticModel());
        body.put("llm", false);

        ObjectNode response = withLlm.scanEndpoint(asset, body);

        assertThat(response.get("semantic").isNull()).isTrue();
        assertThat(response.get("totalFindings").asInt()).isEqualTo(5);
        assertThat(originOf(response, "semantic")).isEmpty();
        // det 与 llm 是两份缓存：把 llm 打开再扫一次不会命中上面那份
        ObjectNode withSemantic = scanBody(2000);
        withSemantic.set("model", semanticModel());
        assertThat(serviceWithFakeLlm(SEMANTIC_REPLIES).scanEndpoint(asset, withSemantic)
                .get("cacheHit").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("质检产物只保留最新一份：scans 目录下的历史 json 会被顺带清掉")
    void scanReportDirectoryKeepsOnlyLatest() throws IOException {
        Path dir = paths.qualityDir(ASSET_ID, "scans");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("2026-01-01.json"), "{}");
        ObjectNode body = scanBody(2000);
        body.set("model", sourceModel("功能1"));

        quality.scanEndpoint(asset, body);

        try (Stream<Path> stream = Files.list(dir)) {
            assertThat(stream.map(path -> path.getFileName().toString()).toList())
                    .containsExactly("latest.json");
        }
    }

    // ── 夹具 ──

    /** 覆盖 {@code semanticOptions} 以注入假模型：真实网关不参与测试，规则→回包按 map 查表。 */
    private QualityPipelineService serviceWithFakeLlm(Map<String, String> replies) {
        return new QualityPipelineService(assetStore, null) {
            @Override
            protected QualitySemantic.Options semanticOptions(AssetDefinition target) {
                return new QualitySemantic.Options(target.storageDir(),
                        (ruleId, prompt, system) -> replies.getOrDefault(ruleId, "{\"issues\":[]}"), null);
            }
        };
    }

    private List<Path> listLlmCache() throws IOException {
        Path dir = asset.storageDir().resolve("quality").resolve("llm-cache");
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.sorted().toList();
        }
    }

    private static List<JsonNode> originOf(ObjectNode response, String origin) {
        List<JsonNode> matched = new ArrayList<>();
        response.get("findings").forEach(finding -> {
            if (origin.equals(finding.path("origin").asText())) {
                matched.add(finding);
            }
        });
        return matched;
    }

    /** 语义夹具源表：与 core 的 QualitySemanticTest 同一份，四条规则都能采到判定项。 */
    private static ObjectNode semanticModel() {
        ArrayNode rows = Json.arr();
        rows.add(semanticRow(1, "00000", "", "手机银行"));
        rows.add(semanticRow(2, "10000", "00000", "账户"));
        ObjectNode balance = semanticRow(3, "10001", "10000", "余额查询");
        balance.put("description", "查询账户余额");
        balance.set("aliases", arrayOf(text("查余额")));
        balance.set("negatives", arrayOf(text("怎么转账")));
        balance.set("keywords", arrayOf(text("余额")));
        balance.set("termSets", arrayOf(text("余额查询")));
        rows.add(balance);
        ObjectNode detail = semanticRow(4, "10002", "10000", "明细查询");
        detail.put("description", "查询交易明细");
        detail.set("aliases", arrayOf(text("查明细")));
        rows.add(detail);
        rows.add(semanticRow(5, "10003", "10000", "转账汇款"));
        ObjectNode model = Json.obj();
        model.put("assetId", "semantic-fixture");
        model.set("rows", rows);
        return SourceModel.normalize(model);
    }

    private static ObjectNode semanticRow(int rowNumber, String funcId, String parentId, String name) {
        ObjectNode row = Json.obj();
        row.put("rowNumber", rowNumber);
        row.put("funcId", funcId);
        row.put("parentId", parentId);
        row.put("name", name);
        row.put("description", "");
        row.set("keywords", Json.arr());
        row.set("termSets", Json.arr());
        row.set("aliases", Json.arr());
        row.set("negatives", Json.arr());
        row.put("rowStatus", "valid");
        return row;
    }

    private ObjectNode scan(ObjectNode model, int offset, int limit) {
        ObjectNode body = scanBody(limit);
        body.put("offset", offset);
        if (model != null) {
            body.set("model", model);
        }
        return quality.scanEndpoint(asset, body);
    }

    private ObjectNode scanFiltered(ObjectNode model, ObjectNode filters) {
        ObjectNode body = scanBody(2000);
        if (model != null) {
            body.set("model", model);
        }
        body.set("filters", filters);
        return quality.scanEndpoint(asset, body);
    }

    private ObjectNode scanBody(int limit) {
        ObjectNode body = Json.obj();
        body.put("asset", ASSET_ID);
        body.set("document", p4Document("sha256:stale"));
        body.put("limit", limit);
        return body;
    }

    private ObjectNode ignoreBody(String action, String kind, String ruleId, String findingId) {
        ObjectNode body = Json.obj();
        body.put("asset", ASSET_ID);
        body.put("action", action);
        body.put("kind", kind);
        if (ruleId != null) {
            body.put("ruleId", ruleId);
        }
        if (findingId != null) {
            body.put("findingId", findingId);
        }
        body.put("reason", "路由豁免测试");
        body.put("operator", "测试");
        return body;
    }

    private static ObjectNode filters(String key, JsonNode value) {
        ObjectNode filters = Json.obj();
        filters.set(key, value);
        return filters;
    }

    private static JsonNode text(String value) {
        return Json.obj().put("v", value).get("v");
    }

    private static ArrayNode array(String... values) {
        ArrayNode node = Json.arr();
        for (String value : values) {
            node.add(value);
        }
        return node;
    }

    /**
     * Node 侧 {@code quality-pipeline-routes.test.js} 的夹具文档。
     * {@code boundDigest} 为 null 时不写 {@code metadata.sourceDigest}（用于草稿回落场景，避免误报 G02）。
     */
    private static ObjectNode p4Document(String boundDigest) {
        ObjectNode document = Json.obj();
        document.put("document_id", "p4-route-test");
        document.put("document_version", "1.0.0");
        ObjectNode templateRef = Json.obj();
        templateRef.put("template_id", "intent-graph-v4");
        templateRef.put("template_version", "1.0.0");
        document.set("template_ref", templateRef);

        ArrayNode nodes = Json.arr();
        ObjectNode root = Json.obj();
        root.put("id", "n-root");
        root.put("type", "ROOT");
        ObjectNode rootProperties = Json.obj();
        rootProperties.put("title", "手机银行");
        rootProperties.put("func_id", "00000");
        root.set("properties", rootProperties);
        nodes.add(root);

        ObjectNode leaf = Json.obj();
        leaf.put("id", "n-leaf");
        leaf.put("type", "LEAF");
        ObjectNode leafProperties = Json.obj();
        leafProperties.put("func_id", "10001");
        leafProperties.put("title", "余额查询");
        leafProperties.put("scenes", scenesFixture());
        leaf.set("properties", leafProperties);
        nodes.add(leaf);
        document.set("nodes", nodes);

        ArrayNode edges = Json.arr();
        ObjectNode edge = Json.obj();
        edge.put("id", "e1");
        edge.put("type", "has_child");
        edge.put("source", "n-root");
        edge.put("target", "n-leaf");
        edges.add(edge);
        document.set("edges", edges);

        ObjectNode metadata = Json.obj();
        if (boundDigest != null) {
            metadata.put("sourceDigest", boundDigest);
        }
        ObjectNode registries = Json.obj();
        registries.set("capabilities", Json.arr());
        metadata.set("v4ResourceRegistries", registries);
        document.set("metadata", metadata);
        return document;
    }

    /** 场景块以 JSON 字符串形式存在 properties.scenes 里，串本身也参与 semanticDigest。 */
    private static String scenesFixture() {
        ObjectNode scene = Json.obj();
        scene.put("scene_type", "BAD");
        ObjectNode semantic = Json.obj();
        semantic.put("userGoal", "");
        semantic.put("description", "");
        scene.set("semantic_definition", semantic);
        ObjectNode retrieval = Json.obj();
        retrieval.set("aliases", array("a"));
        retrieval.set("recallTerms", Json.arr());
        retrieval.set("recallTermSets", Json.arr());
        retrieval.set("negativeExamples", Json.arr());
        scene.set("retrieval_profile", retrieval);
        ObjectNode bindings = Json.obj();
        bindings.set("capabilities", array("CAPX"));
        scene.set("bindings", bindings);
        ArrayNode scenes = Json.arr();
        scenes.add(scene);
        return Json.write(scenes);
    }

    private static ObjectNode sourceModel(String name) {
        ObjectNode model = Json.obj();
        model.put("schema", 1);
        model.set("columns", Json.obj());
        ObjectNode row = Json.obj();
        row.put("funcId", "f1");
        row.put("name", name);
        row.put("parentId", "");
        row.put("rowStatus", "valid");
        model.set("rows", arrayOf(row));
        model.set("headers", array("功能ID"));
        return SourceModel.normalize(model);
    }

    private static ArrayNode arrayOf(JsonNode... values) {
        ArrayNode node = Json.arr();
        for (JsonNode value : values) {
            node.add(value);
        }
        return node;
    }

    private static String templateFixture() throws IOException {
        try (InputStream stream = QualityScanEndpointTest.class
                .getResourceAsStream("/fixtures/template.intent.v4.json")) {
            assertThat(stream).as("模板 fixture 应在测试 classpath 上").isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static int total(ObjectNode response) {
        return response.get("totalFindings").asInt();
    }

    private static List<String> findingIds(ObjectNode response) {
        List<String> ids = new ArrayList<>();
        response.get("findings").forEach(finding -> ids.add(finding.get("id").asText()));
        return ids;
    }

    private static List<String> ids(ArrayNode rules) {
        List<String> ids = new ArrayList<>();
        rules.forEach(rule -> ids.add(rule.get("id").asText()));
        return ids;
    }

    private static List<String> actions(JsonNode audit) {
        List<String> values = new ArrayList<>();
        audit.forEach(entry -> values.add(entry.get("action").asText()));
        return values;
    }

    private static ObjectNode pagination(ObjectNode response) {
        ObjectNode node = Json.obj();
        node.put("totalFindings", response.get("totalFindings").asInt());
        node.put("returned", response.get("returned").asInt());
        node.put("offset", response.get("offset").asInt());
        node.put("limit", response.get("limit").asInt());
        node.put("hasMore", response.get("hasMore").asBoolean());
        return node;
    }

    private static List<String> keys(JsonNode node) {
        List<String> names = new ArrayList<>();
        Iterator<String> iterator = node.fieldNames();
        iterator.forEachRemaining(names::add);
        return names;
    }
}

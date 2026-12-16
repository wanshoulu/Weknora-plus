package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.projection.GraphProjector;
import com.graphbuilder.core.review.ReviewStore;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.DataPaths;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 2B-2 路由面对拍的夹具：装载 {@code parity/dump-apply.js} E 段在 Node 版
 * {@code routes/org-graph.js} 上实跑产出的 golden，并铺一份<b>逐字段对应</b>的三资产目录树。
 *
 * <p>归一沿用 {@link EnhanceRoutes#normalized}（同一套 ID/时间戳口径，另加 {@code applyId} 与
 * 归档草稿文件名），本类只负责「golden 读取」与「夹具树」。
 *
 * <p>与 {@code dump-enhance.js} 的夹具树有三处刻意不同，都是 apply 语义逼出来的：
 * <ul>
 *   <li>asset-a 的草稿不是单节点骨架，而是 {@code conflict} 源表的<b>完整投影</b>——apply 要打回
 *       源表再重投影，草稿必须与源表同源，否则第一次应用就会因内容不同而归档；</li>
 *   <li>草稿源表写的是 {@code normalize} 之后的模型（Node 侧写的是 {@code conflict} 变量本身），
 *       于是 {@code after.modelDigest} 才有确定值；</li>
 *   <li>多一个 asset-c：只有草稿文档、没有源表，专门走 {@code fromGraphDocument} 反推分支
 *       （{@code modelSource=derived} ⇒ {@code skipDigestCheck=true}）。</li>
 * </ul>
 */
final class ApplyRoutes {

    private static final String RESOURCE = "/parity/apply-routes-golden.json";

    private static JsonNode golden;

    private ApplyRoutes() {
    }

    // ── golden 装载 ──

    static JsonNode golden() {
        if (golden == null) {
            try (InputStream stream = ApplyRoutes.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-apply.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    /** 一个路由场景的完整记录：{@code {method,url,requestBody,status,envelopeKeys,data,error,after}}。 */
    static ObjectNode scenario(String name) {
        JsonNode node = golden().path("routes").path(name);
        assertThat(node.isObject()).as("golden.routes.%s 应存在", name).isTrue();
        return (ObjectNode) node;
    }

    static int goldenStatus(String name) {
        return scenario(name).get("status").asInt();
    }

    static String goldenUrl(String name) {
        return scenario(name).get("url").asText();
    }

    static String goldenEnvelopeKeys(String name) {
        JsonNode keys = scenario(name).get("envelopeKeys");
        return keys == null || keys.isNull() ? null : keys.asText();
    }

    /** 成功响应体的切片（{@code sliceApplyData} 的产物），已归一；golden 未记录时返回 null。 */
    static String goldenData(String name) {
        JsonNode data = scenario(name).get("data");
        if (data == null || data.isNull()) {
            return null;
        }
        assertThat(data.isTextual()).as("golden.routes.%s.data 应是字符串", name).isTrue();
        return EnhanceRoutes.normalized(Json.read(data.asText()));
    }

    /** 错误体 {@code {code,message}}，已归一；golden 未记录时返回 null。 */
    static String goldenError(String name) {
        JsonNode error = scenario(name).get("error");
        if (error == null || error.isNull()) {
            return null;
        }
        return EnhanceRoutes.normalized(Json.read(error.asText()));
    }

    /** 落盘副作用 {@code after} 整块（tree / 草稿摘要 / metadata / review_log 长度 / 源表摘要与别名），已归一。 */
    static String goldenAfter(String name) {
        JsonNode after = scenario(name).get("after");
        if (after == null || after.isNull()) {
            return null;
        }
        return EnhanceRoutes.normalized(after);
    }

    /** 真实会话的条目形状（{@code taskId/action/field} 与 {@code target}），由 enhance 提议链产出。 */
    static String goldenSessionShape(String key) {
        JsonNode node = golden().path("applySessionShape").path(key);
        assertThat(node.isTextual()).as("golden.applySessionShape.%s 应是字符串", key).isTrue();
        return EnhanceRoutes.normalized(Json.read(node.asText()));
    }

    // ── 夹具树 ──

    static EnhanceRoutes.Harness harness(Path dataDir) throws IOException {
        return EnhanceRoutes.harness(dataDir, ApplyRoutes::buildFixtureTree);
    }

    /** {@code parity/dump-apply.js} 的 {@code buildFixtureTree}：三个资产、三种数据完整度。 */
    static void buildFixtureTree(DataPaths paths, AssetRegistryStore registry) throws IOException {
        ObjectNode document = projectedDocument();
        ObjectNode model = normalizedConflict();
        for (String assetId : List.of("asset-a", "asset-b", "asset-c")) {
            Files.createDirectories(paths.assetStorageDir(assetId));
            Files.writeString(paths.assetTemplate(assetId), EnhanceRoutes.templateFixture(), StandardCharsets.UTF_8);
        }
        // asset-a：模板 + 草稿文档 + 草稿源表（modelSource=draft）
        EnhanceRoutes.writeJson(paths.draft("asset-a"), document);
        EnhanceRoutes.writeJson(paths.draftSourceModel("asset-a"), model);
        // asset-b：只有模板（无草稿无源表 → 应用时 document/model 双缺）
        // asset-c：模板 + 草稿文档，但没有源表 → 走 fromGraphDocument 反推（modelSource=derived）
        EnhanceRoutes.writeJson(paths.draft("asset-c"), document);

        ObjectNode store = Json.obj();
        ArrayNode assets = Json.arr();
        assets.add(EnhanceRoutes.record("asset-a", "甲资产", "应用夹具", "2026-01-01T00:00:00.000Z"));
        assets.add(EnhanceRoutes.record("asset-b", "乙资产", "无数据", "2026-01-02T00:00:00.000Z"));
        assets.add(EnhanceRoutes.record("asset-c", "丙资产", "仅草稿", "2026-01-03T00:00:00.000Z"));
        store.set("assets", assets);
        store.set("builtinMeta", Json.obj());
        registry.saveRegistry(store);
    }

    /** dump 脚本里的 {@code conflict}：规范化之后的源模型（落盘的就是这一份）。 */
    static ObjectNode normalizedConflict() {
        return SourceModel.normalize(conflictModel());
    }

    /** dump 脚本里的 {@code projectedConflict.document}：写进 asset-a / asset-c 的草稿。 */
    static ObjectNode projectedDocument() {
        ObjectNode options = Json.obj();
        options.set("template", template());
        options.put("fileName", "conflict.xlsx");
        return (ObjectNode) GraphProjector.project(normalizedConflict(), options).get("document");
    }

    private static ObjectNode template() {
        try {
            return (ObjectNode) Json.read(EnhanceRoutes.templateFixture());
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /**
     * 与 {@code dump-apply.js} 的 {@code conflictModel()} 同构。
     *
     * <p>和 {@link EnhanceRoutes#conflictModel()} <b>不是同一张表</b>：这份每行都带完整菜单路径，
     * 且 10001 行多了 {@code capabilityRefs} 与 {@code jumpParam}。行内字段顺序无所谓
     * （{@code SourceModel.normalizeRow} 会按规范键序重建），但<b>值</b>必须一致，
     * 否则 {@code after.modelDigest} 与草稿的语义摘要都会分叉。
     */
    static ObjectNode conflictModel() {
        ArrayNode rows = Json.arr();
        rows.add(EnhanceRoutes.modelRow(EnhanceRoutes.row(
                "rowNumber", 1, "funcId", "00000", "name", "手机银行", "path", "手机银行")));
        rows.add(EnhanceRoutes.modelRow(EnhanceRoutes.row(
                "rowNumber", 2, "funcId", "10000", "name", "账户", "parentId", "00000",
                "path", "手机银行>账户")));
        rows.add(EnhanceRoutes.modelRow(EnhanceRoutes.row(
                "rowNumber", 3, "funcId", "10001", "name", "余额查询", "parentId", "10000",
                "path", "手机银行>账户>余额查询", "description", "查询账户余额",
                "aliases", List.of("查余额", "怎么转账"), "keywords", List.of("余额"),
                "termSets", List.of("余额查询"), "negatives", List.of("怎么转账"),
                "intentFlag", true, "capabilityRefs", List.of("CAP001"), "jumpParam", "accountId=1")));
        rows.add(EnhanceRoutes.modelRow(EnhanceRoutes.row(
                "rowNumber", 4, "funcId", "10002", "name", "明细查询", "parentId", "10000",
                "path", "手机银行>账户>明细查询", "description", "查询交易明细",
                "aliases", List.of("查余额"), "intentFlag", true)));
        rows.add(EnhanceRoutes.modelRow(EnhanceRoutes.row(
                "rowNumber", 5, "funcId", "10003", "name", "转账汇款", "parentId", "10000",
                "path", "手机银行>账户>转账汇款", "description", "办理转账",
                "aliases", List.of("转账"), "negatives", List.of("转账", "不要转账"),
                "intentFlag", true)));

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

    /**
     * {@code dump-apply.js} 的 {@code afterAsset(assetId)}：读回落盘产物并抽出可比对的量。
     *
     * <p>不直接比文件内容：草稿与会话里嵌着时间戳和随机 ID，而这两份文件的<b>写盘格式</b>已由
     * {@code AssetStoreDraftTest} / {@code ReviewStoreTest} 逐字段钉住，这里只验「应用之后的状态」。
     */
    static ObjectNode after(EnhanceRoutes.Harness harness, String assetId) throws IOException {
        Path dir = harness.paths().assetStorageDir(assetId);
        JsonNode draft = readJson(dir.resolve("drafts").resolve("org-graph-draft.json"));
        JsonNode model = readJson(dir.resolve("drafts").resolve("source-model.json"));
        ObjectNode after = Json.obj();
        List<String> tree = EnhanceRoutes.tree(dir);
        if (tree == null) {
            after.putNull("tree");
        } else {
            ArrayNode names = Json.arr();
            tree.forEach(names::add);
            after.set("tree", names);
        }
        if (draft == null) {
            after.putNull("draftSemanticDigest");
            after.putNull("draftMetadata");
            after.putNull("draftReviewLog");
        } else {
            after.put("draftSemanticDigest", GraphProjector.semanticDigest(draft));
            after.set("draftMetadata", copyOrNull(draft.get("metadata")));
            JsonNode reviewLog = draft.path("metadata").get("review_log");
            if (reviewLog != null && reviewLog.isArray()) {
                after.put("draftReviewLog", reviewLog.size());
            } else {
                after.putNull("draftReviewLog");
            }
        }
        if (model == null) {
            after.putNull("modelDigest");
            after.putNull("modelAliases");
        } else {
            ObjectNode normalized = SourceModel.normalize(model);
            after.put("modelDigest", normalized.get("canonicalDigest").asText());
            StringBuilder aliases = new StringBuilder();
            for (JsonNode row : normalized.get("rows")) {
                if (aliases.length() > 0) {
                    aliases.append(',');
                }
                aliases.append(row.get("funcId").asText()).append('=');
                ArrayNode values = (ArrayNode) row.get("aliases");
                for (int index = 0; index < values.size(); index += 1) {
                    if (index > 0) {
                        aliases.append('/');
                    }
                    aliases.append(values.get(index).asText());
                }
            }
            after.put("modelAliases", aliases.toString());
        }
        return after;
    }

    /** {@code dump-apply.js} 的 {@code copySession(from, to, reviewId)}：只改 assetId，其余原样搬。 */
    static void copySession(EnhanceRoutes.Harness harness, String fromAsset, String toAsset, String reviewId)
            throws IOException {
        ObjectNode session = ReviewStore.loadReview(
                harness.assetStore().reviewsDir(harness.orgGraph().resolve(fromAsset)), null, reviewId);
        session.put("assetId", toAsset);
        Path target = harness.assetStore().reviewsDir(harness.orgGraph().resolve(toAsset))
                .resolve(reviewId + ".json");
        Files.createDirectories(target.getParent());
        Files.writeString(target, Json.writePretty(session), StandardCharsets.UTF_8);
    }

    private static JsonNode copyOrNull(JsonNode value) {
        return value == null ? NullNode.getInstance() : value.deepCopy();
    }

    private static JsonNode readJson(Path file) {
        if (!Files.exists(file)) {
            return null;
        }
        try {
            return Json.read(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }
}

package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.projection.GraphProjector;
import com.graphbuilder.server.web.Api;
import com.graphbuilder.server.web.GlobalExceptionHandler;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code POST /api/org-graph/reviews/apply} 路由面，逐场景对齐 {@code parity/dump-apply.js}
 * E 段在 Node 版 {@code routes/org-graph.js} 上实跑产出的 golden。
 *
 * <p>会话是<b>真跑一遍</b> {@code POST /enhance/proposals} 得到的（不是手搓条目）：apply 的输入
 * 形状由 enhance 决定，两者对不上时这里会先炸，比 core 的 {@code ReviewApplyTest} 手搓条目更接近
 * 真实链路。会话条目的形状另由 {@link #sessionShapeMatchesNodeGolden} 单独钉住。
 *
 * <p>每个用例各铺一棵全新夹具树（{@code @TempDir} + {@code @BeforeEach}），对应 dump 脚本里
 * 「写盘场景之前一定 {@code buildFixtureTree()}」的纪律——{@code applySaved} 会改写草稿与源表，
 * 场景之间串味会让后一个场景的摘要对不上。
 *
 * <p>错误场景不只断言异常类型，而是把异常交给真实的 {@link GlobalExceptionHandler} 渲染，
 * 再比对状态码与响应体：{@code reviewId: "  "} 在 Node 侧是裸 {@code throw new Error}，
 * HTTP 面为 {@code 500 + ORG_GRAPH_ERROR}，Java 侧靠 {@code IllegalStateException} 落到
 * {@code onUnexpected} 才能给出同一份响应（换成带 code 的 {@code GraphBuilderException}
 * 或 {@code IllegalArgumentException} 都会跑偏）。
 */
@DisplayName("审核应用路由：POST /reviews/apply")
class ReviewApplyEndpointTest {

    private static final GlobalExceptionHandler HANDLER = new GlobalExceptionHandler();

    @TempDir
    Path dataDir;

    private EnhanceRoutes.Harness harness;

    /** 本用例内已生成的会话（dump 脚本的 {@code ensureSession}），null 表示还没生成。 */
    private Session session;

    @BeforeEach
    void setUp() throws IOException {
        harness = ApplyRoutes.harness(dataDir);
    }

    // ── 错误出口 ──

    @Test
    @DisplayName("缺 reviewId → 400 ORG_GRAPH_REVIEW_ID_REQUIRED（在会话查询之前）")
    void applyMissingReviewId() {
        assertError("applyMissingReviewId", () -> apply("asset-a", body("asset", "asset-a")));
    }

    @Test
    @DisplayName("reviewId 是空白串 → 500 ORG_GRAPH_ERROR：Node 侧 text() 会 trim，空串撞上 loadReview 的裸 throw")
    void applyBlankReviewId() {
        ObjectNode body = body("asset", "asset-a");
        body.put("reviewId", "  ");
        assertError("applyBlankReviewId", () -> apply("asset-a", body));
    }

    @Test
    @DisplayName("会话不存在 → 404 ORG_GRAPH_REVIEW_NOT_FOUND")
    void applyUnknownReview() {
        ObjectNode body = body("asset", "asset-a");
        body.put("reviewId", "rv-nope");
        assertError("applyUnknownReview", () -> apply("asset-a", body));
    }

    @Test
    @DisplayName("资产不存在 → 404 ORG_GRAPH_ASSET_NOT_FOUND（发生在 resolve 阶段，早于任何审核逻辑）")
    void applyUnknownAsset() {
        ObjectNode body = body("asset", "nope");
        body.put("reviewId", "rv-x");
        assertError("applyUnknownAsset", () -> apply("nope", body));
    }

    @Test
    @DisplayName("scope=version → 400 ORG_GRAPH_QUALITY_DRAFT_ONLY：闸在会话校验之后，所以会话必须先存在")
    void applyVersionScope() {
        ObjectNode body = body("asset", "asset-a");
        body.put("reviewId", ensureSession().reviewId);
        body.put("scope", "version");
        assertError("applyVersionScope", () -> apply("asset-a", body));
    }

    // ── 成功出口（不写盘 / 写盘）──

    @Test
    @DisplayName("未决策直接应用：actionable=0，但只要有文档就照走 save 分支（Node 的判定只看 document）")
    void applyPendingOnly() throws IOException {
        ObjectNode body = body("asset", "asset-a");
        body.put("reviewId", ensureSession().reviewId);

        assertSuccess("applyPendingOnly", "asset-a", body, false);
    }

    @Test
    @DisplayName("save=false：决策落盘、补丁只算不写，草稿与源表原封不动，响应多一个 modelDigest")
    void applyDecideSaveFalse() throws IOException {
        ObjectNode body = body("asset", "asset-a");
        body.put("reviewId", ensureSession().reviewId);
        body.set("decisions", decisionsOf());
        body.put("save", false);

        assertSuccess("applyDecideSaveFalse", "asset-a", body, false);
    }

    @Test
    @DisplayName("保存分支：源表补丁 + 语义边补丁 + 重投影，旧草稿归档成一对文件（草稿 + 源表快照）")
    void applySaved() throws IOException {
        ObjectNode body = body("asset", "asset-a");
        body.put("reviewId", ensureSession().reviewId);
        body.set("decisions", decisionsOf());
        body.put("operator", "赵六");

        assertSuccess("applySaved", "asset-a", body, true);
    }

    @Test
    @DisplayName("edit 的值与原值等效时 → NO_EFFECT：文档没变就不归档，但 review_log 仍写进 metadata")
    void applyEditValue() throws IOException {
        ObjectNode decision = Json.obj();
        decision.put("proposalId", ensureSession().pick("E02", 0).proposalId);
        decision.put("action", "edit");
        ArrayNode value = Json.arr();
        value.add("人工改写的负例");
        decision.set("value", value);
        ArrayNode decisions = Json.arr();
        decisions.add(decision);

        ObjectNode body = body("asset", "asset-a");
        body.put("reviewId", session.reviewId);
        body.put("operator", "钱七");
        body.set("decisions", decisions);

        assertSuccess("applyEditValue", "asset-a", body, false);
    }

    @Test
    @DisplayName("asset 走 query 参数（body 里没有）：锁键与响应都与 body 传参时一致")
    void applyQueryAsset() throws IOException {
        ObjectNode body = Json.obj();
        body.put("reviewId", ensureSession().reviewId);
        body.set("decisions", decisionsOf());
        body.put("save", false);

        assertSuccess("applyQueryAsset", "asset-a", body, false);
    }

    @Test
    @DisplayName("请求自带源表快照：modelSource=request，补丁打在快照上，磁盘上的草稿源表不受影响")
    void applyWithRequestModel() throws IOException {
        ArrayNode rows = Json.arr();
        rows.add(EnhanceRoutes.modelRow(EnhanceRoutes.row("funcId", "00000", "name", "手机银行")));
        rows.add(EnhanceRoutes.modelRow(EnhanceRoutes.row(
                "funcId", "10003", "name", "转账汇款", "parentId", "00000",
                "negatives", List.of("转账", "不要转账"))));
        ObjectNode model = Json.obj();
        model.put("schema", 1);
        ArrayNode headers = Json.arr();
        headers.add("功能ID");
        headers.add("功能名称");
        headers.add("上级功能ID");
        model.set("headers", headers);
        model.set("rows", rows);

        ObjectNode decision = Json.obj();
        decision.put("proposalId", ensureSession().pick("E02", 0).proposalId);
        decision.put("action", "accept");
        ArrayNode decisions = Json.arr();
        decisions.add(decision);

        ObjectNode body = body("asset", "asset-a");
        body.put("reviewId", session.reviewId);
        body.put("save", false);
        body.set("model", model);
        body.set("decisions", decisions);

        assertSuccess("applyWithRequestModel", "asset-a", body, false);
    }

    @Test
    @DisplayName("无数据资产：document/model 双缺 → row 补丁全部 MODEL_REQUIRED，saved=false")
    void applyNoData() throws IOException {
        String reviewId = ensureSession().reviewId;
        ApplyRoutes.copySession(harness, "asset-a", "asset-b", reviewId);

        ObjectNode body = body("asset", "asset-b");
        body.put("reviewId", reviewId);
        body.put("save", false);
        body.set("decisions", singleAccept("E02"));

        assertSuccess("applyNoData", "asset-b", body, false);
    }

    @Test
    @DisplayName("仅有草稿文档：源模型走 fromGraphDocument 反推（skipDigestCheck=true），应用后源表首次落盘")
    void applyDerivedModel() throws IOException {
        String reviewId = ensureSession().reviewId;
        ApplyRoutes.copySession(harness, "asset-a", "asset-c", reviewId);

        ObjectNode body = body("asset", "asset-c");
        body.put("reviewId", reviewId);
        body.set("decisions", singleAccept("E02"));

        assertSuccess("applyDerivedModel", "asset-c", body, false);
    }

    // ── 会话形状 ──

    @Test
    @DisplayName("真实会话条目的 taskId/action/field 与 target 形状（apply 的输入契约，core 侧手搓条目以此为准）")
    void sessionShapeMatchesNodeGolden() {
        Session created = ensureSession();
        ArrayNode tasks = Json.arr();
        ArrayNode targets = Json.arr();
        for (Item item : created.items) {
            tasks.add(item.taskId + "/" + item.action + "/" + (item.field.isEmpty() ? "-" : item.field));
            targets.add(item.target);
        }
        assertThat(EnhanceRoutes.normalized(tasks)).isEqualTo(ApplyRoutes.goldenSessionShape("tasks"));
        assertThat(EnhanceRoutes.normalized(targets)).isEqualTo(ApplyRoutes.goldenSessionShape("targets"));
    }

    // ── 断言 ──

    /**
     * @param withDocument golden 是否录了整份文档（dump 脚本的 {@code fullDocument}，只有 applySaved 开）
     */
    private void assertSuccess(String scenario, String assetId, ObjectNode body, boolean withDocument)
            throws IOException {
        ObjectNode data = apply(assetId, body);
        ObjectNode envelope = Api.ok(data);
        ArrayNode envelopeKeys = Json.arr();
        envelope.fieldNames().forEachRemaining(envelopeKeys::add);
        assertThat(Json.write(envelopeKeys)).as("%s envelopeKeys", scenario)
                .isEqualTo(ApplyRoutes.goldenEnvelopeKeys(scenario));
        assertThat(EnhanceRoutes.normalized(slice(data, withDocument)))
                .as("golden.routes.%s.data", scenario)
                .isEqualTo(ApplyRoutes.goldenData(scenario));

        String goldenAfter = ApplyRoutes.goldenAfter(scenario);
        if (goldenAfter != null) {
            assertThat(EnhanceRoutes.normalized(ApplyRoutes.after(harness, assetId)))
                    .as("golden.routes.%s.after", scenario)
                    .isEqualTo(goldenAfter);
        }
    }

    private void assertError(String scenario, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(Exception.class, error -> {
            ResponseEntity<ObjectNode> response = render(error);
            assertThat(response.getStatusCode().value()).as("%s status", scenario)
                    .isEqualTo(ApplyRoutes.goldenStatus(scenario));
            ObjectNode body = response.getBody();
            ArrayNode envelopeKeys = Json.arr();
            body.fieldNames().forEachRemaining(envelopeKeys::add);
            assertThat(Json.write(envelopeKeys)).as("%s envelopeKeys", scenario)
                    .isEqualTo(ApplyRoutes.goldenEnvelopeKeys(scenario));
            // golden 录的是信封里的 error 子对象（{code,message}），不是整个响应体
            assertThat(EnhanceRoutes.normalized(body.get("error"))).as("golden.routes.%s.error", scenario)
                    .isEqualTo(ApplyRoutes.goldenError(scenario));
        });
    }

    /** 按 Spring 的 @ExceptionHandler 就近匹配规则分派，复用真实的异常翻译器。 */
    private static ResponseEntity<ObjectNode> render(Exception error) {
        if (error instanceof GraphBuilderException domain) {
            return HANDLER.onGraphBuilderError(domain);
        }
        if (error instanceof IllegalArgumentException argument) {
            return HANDLER.onIllegalArgument(argument);
        }
        return HANDLER.onUnexpected(error);
    }

    private ObjectNode apply(String assetId, ObjectNode body) {
        return harness.quality().applyEndpoint(harness.orgGraph().resolve(assetId), body);
    }

    /** dump 脚本的 {@code sliceApplyData(data, withDocument)}：只切路由面关心的量。 */
    private static ObjectNode slice(ObjectNode data, boolean withDocument) {
        ObjectNode sliced = Json.obj();
        ArrayNode keys = Json.arr();
        data.fieldNames().forEachRemaining(keys::add);
        sliced.set("keys", keys);
        for (String key : List.of("saved", "reviewId", "summary", "warnings", "applied", "recheck",
                "sessionStats")) {
            sliced.set(key, data.get(key));
        }
        ArrayNode itemsApply = Json.arr();
        for (JsonNode entry : data.path("items")) {
            ObjectNode item = Json.obj();
            item.set("proposalId", entry.get("proposalId"));
            item.set("decision", entry.get("decision"));
            item.set("apply", entry.get("apply"));
            itemsApply.add(item);
        }
        sliced.set("itemsApply", itemsApply);
        // JS: data.modelDigest === undefined ? null : data.modelDigest——saved 分支根本没这个键
        JsonNode modelDigest = data.get("modelDigest");
        sliced.set("modelDigest", modelDigest == null ? NullNode.getInstance() : modelDigest);
        sliced.set("sourceDigest", data.get("sourceDigest"));
        sliced.set("semanticDigest", data.get("semanticDigest"));
        JsonNode document = data.get("document");
        if (JsonValues.truthy(document)) {
            sliced.put("documentSemanticDigest", GraphProjector.semanticDigest(document));
            JsonNode metadata = document.get("metadata");
            sliced.set("documentMetadata", metadata == null ? NullNode.getInstance() : metadata);
        } else {
            sliced.putNull("documentSemanticDigest");
            sliced.putNull("documentMetadata");
        }
        if (withDocument) {
            sliced.set("document", data.get("document"));
        }
        return sliced;
    }

    // ── 会话夹具 ──

    /** {@code dump-apply.js} 的 {@code decisionsOf(ctx)}：四种决策 + 一个不存在的 proposalId。 */
    private ArrayNode decisionsOf() {
        ArrayNode decisions = Json.arr();
        decisions.add(decision(pick("E02", 0), "accept", null, null));
        decisions.add(decision(pick("E03", 0), "accept", null, "同意建关系"));
        // manual 条目（E05）不给值会被 decideReview 判 MANUAL_REQUIRES_VALUE 忽略，必须走 edit + value
        ArrayNode value = Json.arr();
        value.add("人工补的问法");
        decisions.add(decision(pick("E05", 0), "edit", value, "同意扩写"));
        decisions.add(decision(pick("E02", 1), "reject", null, null));
        ObjectNode unknown = Json.obj();
        unknown.put("proposalId", "pp-not-exists");
        unknown.put("action", "accept");
        decisions.add(unknown);
        return decisions;
    }

    private ArrayNode singleAccept(String taskId) {
        ArrayNode decisions = Json.arr();
        decisions.add(decision(pick(taskId, 0), "accept", null, null));
        return decisions;
    }

    private static ObjectNode decision(Item item, String action, JsonNode value, String note) {
        ObjectNode decision = Json.obj();
        decision.put("proposalId", item.proposalId);
        decision.put("action", action);
        if (value != null) {
            decision.set("value", value);
        }
        if (note != null) {
            decision.put("note", note);
        }
        return decision;
    }

    private Item pick(String taskId, int index) {
        return ensureSession().pick(taskId, index);
    }

    /** 跑一次真实的提议生成，拿到 reviewId 与条目（每个用例各自一棵新树，所以会话也是新的）。 */
    private Session ensureSession() {
        if (session == null) {
            ObjectNode body = body("asset", "asset-a");
            body.put("operator", "golden");
            ObjectNode data = harness.quality().enhanceEndpoint(harness.orgGraph().resolve("asset-a"), body);
            List<Item> items = new ArrayList<>();
            for (JsonNode proposal : data.path("proposals")) {
                items.add(new Item(
                        proposal.path("id").asText(),
                        proposal.path("taskId").asText(),
                        proposal.path("action").asText(),
                        proposal.path("field").asText(),
                        proposal.get("target")));
            }
            session = new Session(data.get("reviewId").asText(), items);
        }
        return session;
    }

    private static ObjectNode body(String key, String value) {
        ObjectNode body = Json.obj();
        body.put(key, value);
        return body;
    }

    /** {@code createSession} 的返回值：会话 ID + 条目摘要（{@code proposalId} 取提议的 {@code id}）。 */
    private static final class Session {
        private final String reviewId;
        private final List<Item> items;

        private Session(String reviewId, List<Item> items) {
            this.reviewId = reviewId;
            this.items = items;
        }

        /** {@code pick(taskId, index)}：命中不到该任务时回落第一条（Node 的 {@code || items[0]}）。 */
        private Item pick(String taskId, int index) {
            List<Item> hits = items.stream().filter(item -> item.taskId.equals(taskId)).toList();
            int at = index;
            return at < hits.size() ? hits.get(at) : items.get(0);
        }
    }

    private record Item(String proposalId, String taskId, String action, String field, JsonNode target) {
    }
}

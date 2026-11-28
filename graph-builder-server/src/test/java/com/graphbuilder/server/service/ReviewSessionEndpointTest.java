package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 审核工作台三个读端点 + 决策端点：{@code GET /reviews}、{@code GET /review-session}、
 * {@code POST /reviews/decide}，逐场景对齐 {@code parity/dump-enhance.js} E 段的 golden。
 *
 * <p>{@code POST /reviews/apply} 不在本批次：它要把被采纳的行级补丁打回源表再重投影整棵图谱，
 * 依赖 {@code source-model.toRows} 与 {@code id-tree-mapper.buildDocumentFromIdTree}
 * （Phase 3 模块），见 docs/00-migration-plan.md 的批次 2B-2。在此之前该端点仍返回 501，
 * 不做半实现。
 *
 * <p>决策链（{@link #decideChainMatchesNodeGolden}）刻意放在<b>一个</b>测试方法里按 golden 的
 * 录制顺序跑完：{@code decideReview} 每次都 {@code save:true} 落盘，后一个场景读的是前一个场景
 * 改写过的会话。拆开测会把「operator 被后一次调用覆盖」「updated=0 不追加 log」这两条
 * 累积语义洗掉——那正是 Node 侧最容易被移植漏掉的地方。
 */
@DisplayName("审核工作台路由：会话清单 / 会话详情 / 批量决策")
class ReviewSessionEndpointTest {

    @TempDir
    Path dataDir;

    private EnhanceRoutes.Harness harness;

    /** 先跑一遍提议生成，拿到真实的 reviewId 与提议条目 ID（决策场景要用）。 */
    private String reviewId;
    private List<String> itemIds;

    @BeforeEach
    void setUp() throws IOException {
        harness = EnhanceRoutes.harness(dataDir);
        ObjectNode body = Json.obj();
        body.put("asset", "asset-a");
        ObjectNode proposals = harness.quality()
                .enhanceEndpoint(harness.orgGraph().resolve("asset-a"), body);
        reviewId = proposals.get("reviewId").asText();
        itemIds = new ArrayList<>();
        proposals.get("proposals").forEach(item -> itemIds.add(item.get("id").asText()));
    }

    // ── GET /reviews ──

    @Test
    @DisplayName("会话清单：{asset, reviews[]}，条目按 updatedAt 倒序且带真实文件字节数")
    void reviewsList() throws IOException {
        ObjectNode data = harness.quality().listReviews(harness.orgGraph().resolve("asset-a"));

        assertThat(EnhanceRoutes.normalized(data)).isEqualTo(EnhanceRoutes.goldenData("reviewsList"));
        assertThat(EnhanceRoutes.tree(qualityDir("asset-a"))).isEqualTo(EnhanceRoutes.goldenTree("reviewsList"));

        // bytes 在对拍里被归零（Node 的固定时钟把 ID 尾串压短了），这里单独验它是磁盘上的真实长度
        Path file = harness.assetStore().reviewsDir(harness.orgGraph().resolve("asset-a"))
                .resolve(reviewId + ".json");
        assertThat(data.path("reviews").get(0).get("bytes").asLong()).isEqualTo(Files.size(file));
    }

    @Test
    @DisplayName("没有会话时清单为空数组（目录不存在也不报错）")
    void reviewsListEmpty() {
        ObjectNode data = harness.quality().listReviews(harness.orgGraph().resolve("asset-b"));

        assertThat(EnhanceRoutes.normalized(data)).isEqualTo(EnhanceRoutes.goldenData("reviewsListEmpty"));
    }

    // ── GET /review-session ──

    @Test
    @DisplayName("会话详情：整份会话原样返回（schema/items/log/stats 全在）")
    void reviewSession() {
        ObjectNode data = harness.quality().reviewSession(harness.orgGraph().resolve("asset-a"), reviewId);

        assertThat(EnhanceRoutes.normalized(data)).isEqualTo(EnhanceRoutes.goldenData("reviewSession"));
    }

    @Test
    @DisplayName("缺 reviewId → 400「缺少 reviewId 参数」；未知 reviewId → 404 且原样回显")
    void reviewSessionErrors() {
        assertGoldenError("reviewSessionMissingId",
                () -> harness.quality().reviewSession(harness.orgGraph().resolve("asset-a"), null));
        assertGoldenError("reviewSessionUnknown",
                () -> harness.quality().reviewSession(harness.orgGraph().resolve("asset-a"), "rv-nope"));
    }

    // ── POST /reviews/decide ──

    @Test
    @DisplayName("决策链：accept/reject 落盘 → 空决策与非数组决策零改动 → 缺字段 400 → skip 覆盖前值")
    void decideChainMatchesNodeGolden() {
        ObjectNode decisions = Json.obj();
        decisions.put("asset", "asset-a");
        decisions.put("reviewId", reviewId);
        decisions.put("operator", "赵六");
        ArrayNode list = Json.arr();
        list.add(decision(itemIds.get(0), "accept").put("note", "同意"));
        list.add(decision(itemIds.get(1), "reject"));
        list.add(decision("pp-nope", "accept"));
        decisions.set("decisions", list);
        assertDecide("decide", decisions);

        // 没带 decisions：零改动、零 ignored，且不追加 log（Node 的判定是 updated > 0 才记）
        ObjectNode none = Json.obj();
        none.put("asset", "asset-a");
        none.put("reviewId", reviewId);
        assertDecide("decideNoDecisions", none);

        // decisions 不是数组：按空数组处理，仍是 200 而不是 400
        ObjectNode notArray = none.deepCopy();
        notArray.put("decisions", "nope");
        assertDecide("decideDecisionsNotArray", notArray);

        // 缺 asset：回落到注册表里的第一个资产（Node 的 resolveAsset 兜底），依旧命中 asset-a
        ObjectNode defaulted = Json.obj();
        defaulted.put("reviewId", reviewId);
        ArrayNode skip = Json.arr();
        skip.add(decision(itemIds.get(0), "skip"));
        defaulted.set("decisions", skip);
        assertDecide("decideDefaultOperator", defaulted);
    }

    @Test
    @DisplayName("决策错误面：缺 reviewId 字段 → 400「字段」，未知会话 → 404")
    void decideErrors() {
        ObjectNode missing = Json.obj();
        missing.put("asset", "asset-a");
        assertGoldenError("decideMissingReviewId", () -> decide(missing));

        ObjectNode unknown = Json.obj();
        unknown.put("asset", "asset-a");
        unknown.put("reviewId", "rv-nope");
        assertGoldenError("decideUnknownReview", () -> decide(unknown));
    }

    @Test
    @DisplayName("决策落盘：会话文件的 items/log/stats 与响应体同源，updatedAt 每次刷新")
    void decidePersistsSession() throws IOException {
        ObjectNode body = Json.obj();
        body.put("asset", "asset-a");
        body.put("reviewId", reviewId);
        ArrayNode list = Json.arr();
        list.add(decision(itemIds.get(2), "accept"));
        body.set("decisions", list);

        ObjectNode data = decide(body);

        Path file = harness.assetStore().reviewsDir(harness.orgGraph().resolve("asset-a"))
                .resolve(reviewId + ".json");
        ObjectNode saved = (ObjectNode) Json.read(file);
        // manual 条目缺值不能直接采纳：这条决策应被 ignored 而不是写进 items
        assertThat(data.get("updated").asInt()).isZero();
        assertThat(data.path("ignored").get(0).path("reason").asText()).isEqualTo("MANUAL_REQUIRES_VALUE");
        assertThat(saved.path("items").get(2).path("decision").asText()).isEqualTo("pending");
        assertThat(EnhanceRoutes.normalized(saved.path("stats")))
                .isEqualTo(EnhanceRoutes.normalized(data.get("stats")));
    }

    // ── 助手 ──

    private static ObjectNode decision(String proposalId, String action) {
        ObjectNode decision = Json.obj();
        decision.put("proposalId", proposalId);
        decision.put("action", action);
        return decision;
    }

    /** 与控制器同口径：body.asset 优先，缺省回落注册表里的第一个资产。 */
    private ObjectNode decide(ObjectNode body) {
        return harness.quality().reviewDecide(
                harness.orgGraph().resolve(JsonValues.trimmedField(body, "asset")), body);
    }

    private void assertDecide(String scenario, ObjectNode body) {
        ObjectNode data = decide(body);
        assertThat(EnhanceRoutes.normalized(data))
                .as("场景 %s 的响应体", scenario)
                .isEqualTo(EnhanceRoutes.goldenData(scenario));
        JsonNode tree = EnhanceRoutes.scenario(scenario).path("after").path("tree");
        if (!tree.isMissingNode() && !tree.isNull()) {
            assertThat(EnhanceRoutes.tree(qualityDir("asset-a"))).isEqualTo(EnhanceRoutes.goldenTree(scenario));
        }
    }

    private Path qualityDir(String assetId) {
        return EnhanceRoutes.qualityDir(harness.paths(), assetId);
    }

    /** golden 里 {@code error} 存的是 {@code JSON.stringify} 的串，比对前先解析回对象。 */
    private static void assertGoldenError(String scenario, ThrowingCallable call) {
        ObjectNode golden = EnhanceRoutes.scenario(scenario);
        JsonNode expected = Json.read(golden.get("error").asText());
        assertThatThrownBy(call).isInstanceOfSatisfying(GraphBuilderException.class, error -> {
            assertThat(error.statusCode()).as("%s status", scenario).isEqualTo(golden.get("status").asInt());
            assertThat(error.code()).as("%s code", scenario).isEqualTo(expected.path("code").asText());
            assertThat(error.getMessage()).as("%s message", scenario)
                    .isEqualTo(expected.path("message").asText());
        });
    }
}

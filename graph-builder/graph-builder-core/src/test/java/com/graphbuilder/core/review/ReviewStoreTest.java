package com.graphbuilder.core.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.quality.EnhanceGolden;
import com.graphbuilder.core.quality.EnhanceProposals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审核会话存储单测，逐段对齐 {@code parity/dump-enhance.js} 的 D 段 golden
 * （Node 侧 {@code tools/review-store.js}）。
 *
 * <p>会话条目不是手搓的，而是先跑一遍 {@link EnhanceProposals#propose}（七类任务同时命中的
 * {@code full} 场景）拿到真实提议报告再喂给 {@code createReview}——这正是 Node 侧
 * {@code runEnhanceProposals} 的顺序。拆开测会漏掉「提议形态变化导致会话条目变化」的回归。
 *
 * <p>时间戳归一：Node 的 golden 钉在固定时钟 {@code 2026-11-07T08:09:10.123Z} 上，Java 走真实时钟。
 * 两者都是 24 字符的 ISO 串，所以归一不会改变 {@code listed[].bytes}——那个字段顺带把
 * 「写盘格式与 Node 逐字节一致」也校验了。两个被人为改写过的时间戳（{@code rv-zzz-older} /
 * {@code rv-aaa-newer}）是排序夹具，归一时必须放过。
 */
@DisplayName("审核会话存储：创建 / 统计 / 决策归约 / 应用回写 / 列表与淘汰")
class ReviewStoreTest {

    private static final String REVIEW_ID = "rv-mw64gxd7-ababab";
    private static final String OLDER = "2026-01-01T00:00:00.000Z";
    private static final String NEWER = "2026-12-01T00:00:00.000Z";
    private static final Pattern INSTANT =
            Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");

    private final EnhanceGolden golden = new EnhanceGolden();

    @TempDir
    Path tempDir;

    private Path reviewsDir;

    @BeforeEach
    void setUp() {
        reviewsDir = ReviewStore.reviewDirFor(tempDir.resolve("store"));
    }

    private static String segment(String name) {
        return EnhanceGolden.segment("reviewStore", name);
    }

    @Test
    @DisplayName("常量与目录约定：SCHEMA_VERSION / DEFAULT_KEEP / <asset>/quality/reviews")
    void constantsAndLayout() {
        ObjectNode node = Json.obj();
        node.put("SCHEMA_VERSION", ReviewStore.SCHEMA_VERSION);
        node.put("DEFAULT_KEEP", ReviewStore.DEFAULT_KEEP);
        assertThat(Json.write(node)).isEqualTo(segment("constants"));

        Path storeDir = tempDir.resolve("store");
        assertThat(Json.write(Json.obj().put("v",
                        storeDir.relativize(ReviewStore.reviewDirFor(storeDir)).toString().replace('\\', '/'))
                        .get("v")))
                .isEqualTo(segment("reviewDirSuffix"));
    }

    @Test
    @DisplayName("newReviewId 形状：rv-<Date.now 的 36 进制>-<3 字节十六进制>")
    void reviewIdShape() {
        assertThat(ReviewStore.newReviewId()).matches("rv-[0-9a-z]+-[0-9a-f]{6}");
    }

    @Test
    @DisplayName("createReview：会话键序、条目形态、落盘文件与 created 日志全部对齐 golden")
    void createReview() throws IOException {
        ObjectNode session = ReviewStore.createReview(reviewsDir, null, fullReport(), "asset-a", "张三",
                REVIEW_ID, Json.read(EnhanceGolden.segment("propose", "fullBaseline")), null);
        assertThat(normalized(Json.write(session))).isEqualTo(normalized(segment("created")));
        assertThat(Json.write(tree(reviewsDir))).isEqualTo(segment("createdFiles"));
        assertThat(normalized(Json.write(read(reviewsDir.resolve(REVIEW_ID + ".json")))))
                .isEqualTo(normalized(segment("savedFile")));
    }

    @Test
    @DisplayName("computeStats：键序固定，未知 decision 不计数，actionable 只算 accepted + edited")
    void computeStats() {
        assertThat(Json.write(ReviewStore.computeStats(fullReport().get("proposals"))))
                .isEqualTo(segment("stats"));
        assertThat(Json.write(ReviewStore.computeStats(Json.arr()))).isEqualTo(segment("statsEmpty"));

        ArrayNode items = Json.arr();
        items.add(Json.obj().put("decision", "nope"));
        items.add(Json.obj().put("action", "manual"));
        items.add(Json.obj().set("apply", Json.obj().put("status", "applied")));
        items.add(Json.obj().set("apply", Json.obj().put("status", "failed")));
        assertThat(Json.write(ReviewStore.computeStats(items))).isEqualTo(segment("statsUnknownDecision"));
    }

    @Test
    @DisplayName("decideReview：四类决策 + 四类 ignored 原因，且不改动传入的原会话")
    void decideReview() throws IOException {
        ObjectNode session = created();
        List<String> ids = idsOf(session);
        String manualId = ids.get(3);

        ReviewStore.DecideResult decided = ReviewStore.decideReview(reviewsDir, null, session,
                decisions(ids, manualId), "李四", true);
        assertThat(normalized(Json.write(decided.session()))).isEqualTo(normalized(segment("decided")));
        assertThat(normalized(Json.write(decided.result()))).isEqualTo(normalized(segment("decideResult")));
        assertThat(Json.write(tree(reviewsDir))).isEqualTo(segment("decidedFiles"));

        // clone 语义：归约只作用于副本，原会话的 items[0] 仍是 pending
        ObjectNode clone = Json.obj();
        clone.put("v", "pending".equals(session.get("items").get(0).get("decision").asText())
                || "skipped".equals(session.get("items").get(0).get("decision").asText()));
        assertThat(Json.write(clone.get("v"))).isEqualTo(segment("decideIsClone"));

        // 空决策：updated 为 0，因此不追加 log 条目
        ReviewStore.DecideResult empty = ReviewStore.decideReview(reviewsDir, null,
                decided.session(), Json.arr(), "", false);
        assertThat(Json.write(empty.result())).isEqualTo(segment("emptyDecisions"));
    }

    @Test
    @DisplayName("recordApplyResults：写回 apply 明细并按状态计数，status 缺失时整个键不出现")
    void recordApplyResults() {
        ObjectNode session = created();
        List<String> ids = idsOf(session);
        ReviewStore.DecideResult decided = ReviewStore.decideReview(reviewsDir, null, session,
                decisions(ids, ids.get(3)), "李四", true);

        ArrayNode applied = Json.arr();
        ObjectNode first = Json.obj();
        first.put("proposalId", ids.get(0));
        first.put("status", "applied");
        ArrayNode value = Json.arr();
        value.add("a");
        first.set("appliedValue", value);
        first.put("verified", true);
        first.set("remaining", Json.arr());
        applied.add(first);
        applied.add(applyEntry(ids.get(1), "failed", "STALE_TARGET"));
        applied.add(applyEntry(ids.get(2), "skipped", "MANUAL_REQUIRES_VALUE"));
        applied.add(applyEntry("pp-nope", "applied", null));
        // 没有 status：JS 的 {status: undefined} 经 JSON.stringify 丢键
        applied.add(Json.obj().put("proposalId", ids.get(3)));

        ObjectNode recorded = ReviewStore.recordApplyResults(decided.session(), applied);
        assertThat(normalized(Json.write(recorded))).isEqualTo(normalized(segment("recorded")));
        assertThat(Json.write(recorded.get("stats"))).isEqualTo(segment("recordedStats"));
    }

    @Test
    @DisplayName("listReviews / latestReview / pruneReviews：按 updatedAt 降序，坏文件与非法文件名被跳过")
    void listLatestAndPrune() throws IOException {
        ObjectNode session = created();
        List<String> ids = idsOf(session);
        ObjectNode decided = ReviewStore.decideReview(reviewsDir, null, session,
                decisions(ids, ids.get(3)), "李四", true).session();

        ReviewStore.saveReview(reviewsDir, null, withReviewId(decided, "rv-zzz-older"));
        ReviewStore.saveReview(reviewsDir, null, withReviewId(decided, "rv-aaa-newer"));
        // 直接改写落盘文件的 updatedAt：绕过 saveReview 的强制盖戳，让三份会话时间戳互不相同，
        // 且刻意与文件名字典序相反（zzz 最新、aaa 最旧），排序口径写错就会立刻暴露
        restamp("rv-zzz-older", NEWER);
        restamp("rv-aaa-newer", OLDER);
        Files.writeString(reviewsDir.resolve("not-a-review.json"), "{}", StandardCharsets.UTF_8);
        Files.writeString(reviewsDir.resolve("rv-broken.json"), "{oops", StandardCharsets.UTF_8);

        assertThat(normalized(Json.write(list(reviewsDir)))).isEqualTo(normalized(segment("listed")));
        assertThat(Json.write(list(tempDir.resolve("nope")))).isEqualTo(segment("listedMissingDir"));

        ObjectNode latest = ReviewStore.latestReview(reviewsDir, null);
        assertThat(Json.write(Json.obj().put("v", latest.get("reviewId").asText()).get("v")))
                .isEqualTo(segment("latestId"));
        assertThat(ReviewStore.latestReview(tempDir.resolve("nope"), null)).isNull();
        assertThat(segment("latestEmpty")).isEqualTo("null");

        ObjectNode pruned = Json.obj();
        pruned.put("v", ReviewStore.pruneReviews(reviewsDir, null, Json.obj().put("k", 1).get("k")));
        assertThat(Json.write(pruned.get("v"))).isEqualTo(Json.write(Json.mapper().valueToTree(
                EnhanceGolden.root().path("reviewStore").path("pruned"))));
        assertThat(Json.write(tree(reviewsDir))).isEqualTo(segment("prunedFiles"));
    }

    @Test
    @DisplayName("loadReview：文件不存在返回 null，由路由层转 404")
    void loadMissing() {
        assertThat(ReviewStore.loadReview(reviewsDir, null, "rv-nope")).isNull();
        assertThat(segment("loadMissing")).isEqualTo("null");
    }

    // ── 夹具 ──

    private ObjectNode fullReport() {
        return EnhanceProposals.propose(new EnhanceProposals.Options(
                golden.taskModel(), golden.taskDocument(), golden.template(),
                EnhanceGolden.syntheticReport(golden.fullFindings()), "asset-a",
                EnhanceGolden.fakeLlm(null), null, "ep-fixed-full", EnhanceGolden.FIXED_NOW, null));
    }

    private ObjectNode created() {
        return ReviewStore.createReview(reviewsDir, null, fullReport(), "asset-a", "张三",
                REVIEW_ID, Json.read(EnhanceGolden.segment("propose", "fullBaseline")), null);
    }

    private static ObjectNode withReviewId(ObjectNode session, String reviewId) {
        ObjectNode copy = session.deepCopy();
        copy.put("reviewId", reviewId);
        return copy;
    }

    private void restamp(String reviewId, String updatedAt) throws IOException {
        Path file = reviewsDir.resolve(reviewId + ".json");
        ObjectNode session = (ObjectNode) Json.read(file);
        session.put("updatedAt", updatedAt);
        Files.writeString(file, Json.writePretty(session), StandardCharsets.UTF_8);
    }

    private static List<String> idsOf(ObjectNode session) {
        List<String> ids = new ArrayList<>();
        session.get("items").forEach(item -> ids.add(item.get("proposalId").asText()));
        return ids;
    }

    private static ObjectNode applyEntry(String proposalId, String status, String reason) {
        ObjectNode entry = Json.obj();
        entry.put("proposalId", proposalId);
        entry.put("status", status);
        if (reason != null) {
            entry.put("reason", reason);
        }
        return entry;
    }

    /** 与 dump-enhance.js D 段完全同序的 14 条决策，覆盖四类决策与四类 ignored 原因。 */
    private static ArrayNode decisions(List<String> ids, String manualId) {
        ArrayNode decisions = Json.arr();
        decisions.add(decision(ids.get(0), "ACCEPT", " 采纳 ", null, false));
        decisions.add(decision(ids.get(1), "reject", "不合适", null, false));
        decisions.add(decision(ids.get(2), "skip", null, null, false));
        ArrayNode edited = Json.arr();
        edited.add("改写后的别名");
        decisions.add(decision(ids.get(3), "edit", null, edited, false));
        decisions.add(decision(manualId, "accept", null, null, false));
        decisions.add(decision(manualId, "edit", null, null, false));
        decisions.add(decision(ids.get(4), "edit", null, null, false));
        decisions.add(decision(ids.get(5), "nonsense", null, null, false));
        decisions.add(decision("pp-does-not-exist", "accept", null, null, false));
        decisions.add(decision(null, "accept", null, null, false));
        decisions.addNull();
        decisions.add(decision("   ", "accept", null, null, false));
        decisions.add(decision(ids.get(7), "accept", null, Json.obj().put("v", "").get("v"), true));
        decisions.add(decision(ids.get(8), "accept", null, null, true));
        return decisions;
    }

    /**
     * @param nullValue {@code true} 表示显式写 {@code value: null}，{@code false} 表示压根不写 value 键
     *                  ——两者在 {@code hasOwnProperty('value')} 判定下是不同分支
     */
    private static ObjectNode decision(String proposalId, String action, String note, JsonNode value,
                                       boolean nullValue) {
        ObjectNode node = Json.obj();
        if (proposalId != null) {
            node.put("proposalId", proposalId);
        }
        node.put("action", action);
        if (note != null) {
            node.put("note", note);
        }
        if (value != null) {
            node.set("value", value);
        } else if (nullValue) {
            node.putNull("value");
        }
        return node;
    }

    private static ArrayNode list(Path dir) {
        ArrayNode node = Json.arr();
        ReviewStore.listReviews(dir, null).forEach(node::add);
        return node;
    }

    private static ObjectNode read(Path file) throws IOException {
        return (ObjectNode) Json.read(file);
    }

    /** {@code treeOf} 的等价物：目录内文件的相对路径，按名字排序。 */
    private static ArrayNode tree(Path dir) throws IOException {
        ArrayNode node = Json.arr();
        if (!Files.isDirectory(dir)) {
            return node;
        }
        List<String> names = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            stream.forEach(file -> names.add(dir.relativize(file).toString().replace('\\', '/')));
        }
        names.sort(String::compareTo);
        names.forEach(node::add);
        return node;
    }

    /** 把真实时钟产出的 ISO 串换成 golden 钉住的固定时钟；两个排序夹具时间戳放过。 */
    private static String normalized(String json) {
        Matcher matcher = INSTANT.matcher(json);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String value = matcher.group();
            String replacement = value.equals(OLDER) || value.equals(NEWER) ? value : EnhanceGolden.FIXED_NOW;
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }
}

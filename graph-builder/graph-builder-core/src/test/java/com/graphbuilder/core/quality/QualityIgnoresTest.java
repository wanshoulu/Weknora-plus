package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.Timestamps;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 质量豁免存储：规则级 + 单条 finding 级，带过期与追加式审计流水。
 * 与 Node 侧 {@code tests/quality-ignores.test.js} 同源。
 */
class QualityIgnoresTest {

    private static final String FINDING_ID = "qf-0123456789abcdef";

    private static ObjectNode input(String... keyValues) {
        ObjectNode node = Json.obj();
        for (int index = 0; index < keyValues.length; index += 2) {
            node.put(keyValues[index], keyValues[index + 1]);
        }
        return node;
    }

    @Test
    @DisplayName("空目录读到空存储：schema=2、updatedAt 空串、entries/audit 为空数组")
    void emptyStoreShape(@TempDir Path dir) {
        ObjectNode store = QualityIgnores.load(dir);

        assertThat(store.get("schema").asInt()).isEqualTo(QualityIgnores.SCHEMA);
        assertThat(store.get("updatedAt").asText()).isEmpty();
        assertThat(store.get("entries")).isEmpty();
        assertThat(store.get("audit")).isEmpty();
        assertThat(QualityIgnores.storePath(dir)).isEqualTo(dir.resolve("quality").resolve("ignores.json"));
    }

    @Test
    @DisplayName("新增规则级豁免：条目落盘 + 审计流水，ruleId 大小写归一")
    void addRuleIgnorePersistsEntryAndAudit(@TempDir Path dir) {
        QualityIgnores.IgnoreResult result = QualityIgnores.addRuleIgnore(dir,
                input("ruleId", "g02", "reason", "存量数据待重投影", "operator", "张三"));

        assertThat(result.entry().get("kind").asText()).isEqualTo("rule");
        assertThat(result.entry().get("ruleId").asText()).isEqualTo("G02");
        assertThat(result.entry().get("code").asText()).isEqualTo("GRAPH_STRUCTURAL_DEFECT");
        assertThat(result.entry().get("operator").asText()).isEqualTo("张三");
        assertThat(result.store().get("entries")).hasSize(1);
        assertThat(result.store().get("audit")).hasSize(1);
        assertThat(result.store().path("audit").get(0).get("action").asText())
                .isEqualTo(QualityIgnores.ACTION_RULE_ADD);
        assertThat(result.store().get("updatedAt").asText()).isNotEmpty();

        // 落盘格式必须是两空格缩进（与 Node 版共用同一份文件）
        assertThat(Files.exists(QualityIgnores.storePath(dir))).isTrue();
        assertThat(QualityIgnores.load(dir).get("entries")).hasSize(1);
    }

    @Test
    @DisplayName("原因必填、规则必须已注册、同规则不可重复豁免")
    void addRuleIgnoreValidatesInput(@TempDir Path dir) {
        assertThatThrownBy(() -> QualityIgnores.addRuleIgnore(dir, input("ruleId", "G02")))
                .isInstanceOf(GraphBuilderException.class)
                .extracting(error -> ((GraphBuilderException) error).code())
                .isEqualTo("QUALITY_IGNORE_REASON_REQUIRED");

        assertThatThrownBy(() -> QualityIgnores.addRuleIgnore(dir,
                input("ruleId", "NOPE", "reason", "x")))
                .isInstanceOf(GraphBuilderException.class)
                .extracting(error -> ((GraphBuilderException) error).code())
                .isEqualTo("QUALITY_IGNORE_RULE_UNKNOWN");

        QualityIgnores.addRuleIgnore(dir, input("ruleId", "G02", "reason", "首次"));
        assertThatThrownBy(() -> QualityIgnores.addRuleIgnore(dir, input("ruleId", "G02", "reason", "重复")))
                .isInstanceOf(GraphBuilderException.class)
                .extracting(error -> ((GraphBuilderException) error).code())
                .isEqualTo("QUALITY_IGNORE_DUPLICATE");
    }

    @Test
    @DisplayName("撤销规则级豁免：条目移除、审计追加；重复撤销报 NOT_FOUND")
    void removeRuleIgnoreAppendsAudit(@TempDir Path dir) {
        QualityIgnores.addRuleIgnore(dir, input("ruleId", "G02", "reason", "首次"));

        QualityIgnores.IgnoreResult removed = QualityIgnores.removeRuleIgnore(dir,
                input("ruleId", "G02", "reason", "已修复"));

        assertThat(removed.store().get("entries")).isEmpty();
        assertThat(removed.store().get("audit")).hasSize(2);
        assertThat(removed.store().path("audit").get(1).get("action").asText())
                .isEqualTo(QualityIgnores.ACTION_RULE_REMOVE);

        assertThatThrownBy(() -> QualityIgnores.removeRuleIgnore(dir, input("ruleId", "G02")))
                .isInstanceOf(GraphBuilderException.class)
                .extracting(error -> ((GraphBuilderException) error).code())
                .isEqualTo("QUALITY_IGNORE_NOT_FOUND");
    }

    @Test
    @DisplayName("finding 级豁免：指纹格式必须是 qf- + 16 位小写十六进制")
    void addFindingIgnoreValidatesFingerprint(@TempDir Path dir) {
        assertThatThrownBy(() -> QualityIgnores.addFindingIgnore(dir,
                input("findingId", "not-a-fingerprint", "ruleId", "G02", "reason", "x")))
                .isInstanceOf(GraphBuilderException.class)
                .extracting(error -> ((GraphBuilderException) error).code())
                .isEqualTo("QUALITY_IGNORE_FINDING_INVALID");

        QualityIgnores.IgnoreResult result = QualityIgnores.addFindingIgnore(dir,
                input("findingId", FINDING_ID, "ruleId", "G02", "reason", "已确认无需处理",
                        "message", "自环边"));

        assertThat(result.entry().get("kind").asText()).isEqualTo("finding");
        assertThat(result.entry().get("findingId").asText()).isEqualTo(FINDING_ID);
        assertThat(result.entry().get("message").asText()).isEqualTo("自环边");
        assertThat(QualityIgnores.activeFindingIds(dir, Instant.now())).containsExactly(FINDING_ID);
    }

    @Test
    @DisplayName("过期豁免不再生效：listActive 标记 active=false，且不出现在活动清单")
    void expiredEntriesAreInactive(@TempDir Path dir) {
        QualityIgnores.addRuleIgnore(dir, input("ruleId", "G01", "reason", "已过期",
                "expiresAt", Timestamps.iso(Instant.now().minusSeconds(3600))));
        QualityIgnores.addRuleIgnore(dir, input("ruleId", "G02", "reason", "仍生效",
                "expiresAt", Timestamps.iso(Instant.now().plusSeconds(3600))));

        ObjectNode active = QualityIgnores.listActive(dir, Instant.now());

        assertThat(active.get("ruleIds")).hasSize(1);
        assertThat(active.path("ruleIds").get(0).asText()).isEqualTo("G02");
        assertThat(active.get("entries")).hasSize(2);
        assertThat(active.path("entries").get(0).get("active").booleanValue()).isFalse();
        assertThat(active.path("entries").get(1).get("active").booleanValue()).isTrue();
        assertThat(QualityIgnores.activeRuleIds(dir, Instant.now())).containsExactly("G02");
    }

    @Test
    @DisplayName("到期时间归一：写入即转成 3 位毫秒 ISO；非法格式报错；空值表示永不过期")
    void expiresAtIsNormalizedOnWrite(@TempDir Path dir) {
        QualityIgnores.IgnoreResult result = QualityIgnores.addRuleIgnore(dir,
                input("ruleId", "G02", "reason", "限期豁免", "expiresAt", "2026-12-01T00:00:00Z"));

        assertThat(result.entry().get("expiresAt").asText()).isEqualTo("2026-12-01T00:00:00.000Z");

        assertThatThrownBy(() -> QualityIgnores.addRuleIgnore(dir,
                input("ruleId", "G01", "reason", "x", "expiresAt", "下个月")))
                .isInstanceOf(GraphBuilderException.class)
                .extracting(error -> ((GraphBuilderException) error).code())
                .isEqualTo("QUALITY_IGNORE_EXPIRES_INVALID");

        QualityIgnores.IgnoreResult forever = QualityIgnores.addRuleIgnore(dir,
                input("ruleId", "G01", "reason", "永久豁免"));
        assertThat(forever.entry().get("expiresAt").isNull()).isTrue();
    }

    @Test
    @DisplayName("坏文件按空存储处理（不抛异常、不清空审计以外的东西）")
    void corruptStoreFallsBackToEmpty(@TempDir Path dir) throws Exception {
        Path file = QualityIgnores.storePath(dir);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{ 这不是 JSON");

        ObjectNode store = QualityIgnores.load(dir);

        assertThat(store.get("entries")).isEmpty();
        assertThat(store.get("audit")).isEmpty();
    }

    @Test
    @DisplayName("落盘为两空格缩进的 JSON，可被 Node 版直接读取")
    void storeIsWrittenWithTwoSpaceIndent(@TempDir Path dir) throws Exception {
        QualityIgnores.addRuleIgnore(dir, input("ruleId", "G02", "reason", "存量待重投影"));

        String text = Files.readString(QualityIgnores.storePath(dir));

        assertThat(text).startsWith("{\n  \"schema\": 2,\n  \"updatedAt\":");
        assertThat(text).contains("\n  \"entries\": [\n    {\n      \"kind\": \"rule\",");
    }

    @Test
    @DisplayName("审计动作常量与 Node 侧一致（前端按 action 渲染时间线）")
    void actionConstantsMatchNode() {
        assertThat(QualityIgnores.ACTION_RULE_ADD).isEqualTo("ignore.rule.added");
        assertThat(QualityIgnores.ACTION_RULE_REMOVE).isEqualTo("ignore.rule.removed");
        assertThat(QualityIgnores.ACTION_FINDING_ADD).isEqualTo("ignore.finding.added");
        assertThat(QualityIgnores.ACTION_FINDING_REMOVE).isEqualTo("ignore.finding.removed");
        assertThat(QualityIgnores.FILE_NAME).isEqualTo("ignores.json");
        assertThat(Json.write(QualityIgnores.emptyStore()))
                .isEqualTo("{\"schema\":2,\"updatedAt\":\"\",\"entries\":[],\"audit\":[]}");
    }
}

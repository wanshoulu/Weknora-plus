package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.service.ExtractRoutes.TestClock;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * D 段：内存态进度表 {@code setExtractProgress / getExtractProgress}（18 例）。
 *
 * <p>Node 侧的 {@code extractJobProgress} 是<b>模块级 Map</b>、没有导出的清空口子，
 * 生成器靠「每个用例换一个新 jobId」来隔离。Java 侧照抄这个结构：整段共用<b>一张</b>表，
 * 按 golden 的 {@code progressSteps} 顺序跑完（于是 {@code getEmptyJobId} 必须在
 * {@code emptyJobIdIsARealKey} 之前，否则空串键已经被占用、那条用例就测不到「查不到」了）。
 *
 * <p>时钟全程由 golden 驱动：生成器<b>打桩了 {@code Date.now}</b>，每步记 {@code base + at}，
 * Java 侧用 {@link TestClock#fix} 喂同一个绝对值。于是 {@code updatedAt} 是可比对的<b>确定值</b>
 * 而不是「擦成哨兵」，用错时钟会直接红。
 *
 * <p>四个必须钉住的语义见 {@link ExtractProgressRegistry} 类注释；这里逐条对应的用例是
 * {@code extraMergedAfterCoreKeys}（Object.assign 键序）、{@code overwriteDropsExtra}
 * （整对象覆盖会抹掉漏带的 {@code gleanTotal}）、{@code completedAndTotalAreNotCoerced}
 * （字符串原样存）、{@code numberJobIdCoercedByMap}（数字键 ≠ 字符串键）、
 * {@code ttlExactBoundaryStillAlive} / {@code ttlExpiredReturnsNull} / {@code ttlExpiredDeletesEntry}
 * （严格 {@code >} 的 30 分钟 TTL，且过期时顺手删掉）。
 */
@DisplayName("抽取进度表：set/get 的 18 个用例")
class ExtractProgressRegistryTest {

    @AfterAll
    static void guard() {
        ExtractRoutes.assertSectionSize("progress");
        ExtractRoutes.assertSectionCovered("progress");
    }

    /**
     * 台账 #172（#153 / #163 家族的新站点）：JS 的 {@code Object.keys} <b>看得见值为 undefined 的键</b>，
     * 而 Java 的 {@link ObjectNode} 表达不出「值为 undefined 的键」。
     *
     * <p>golden 的 {@code undefinedCompleted} 记了 4 个键，序列化结果却只有 2 个
     * （{@code JSON.stringify} 把 {@code completed: undefined} 整个丢掉）。Java 侧把这几项从
     * 期望里剔掉再比键序，同时 {@code result} 串<b>逐字全比</b>——序列化那一半是完全可对拍的，
     * 只有「直接数返回对象的键」这一半不可表达。
     */
    private static final Map<String, List<String>> UNDEFINED_KEYS =
            Map.of("undefinedCompleted", List.of("completed", "total"));

    @Test
    @DisplayName("18 例逐步对拍：result / keys / updatedAtOffset 三项")
    void progressScriptReplay() {
        TestClock clock = new TestClock();
        ExtractProgressRegistry registry = new ExtractProgressRegistry(clock);
        long base = ExtractRoutes.progressBase();
        List<String> executed = new ArrayList<>();
        for (String name : ExtractRoutes.names("progress")) {
            executed.add(name);
            JsonNode spec = ExtractRoutes.record("progress", name);
            assertThat(spec.path("base").asLong()).as("progress.%s 的 base", name).isEqualTo(base);
            for (JsonNode step : Json.read(spec.path("steps").asText())) {
                clock.fix(base + step.path("at").asLong());
                if ("set".equals(step.path("op").asText())) {
                    registry.set(ExtractRoutes.arg(step, "jobId"), ExtractRoutes.arg(step, "completed"),
                            ExtractRoutes.arg(step, "total"), ExtractRoutes.arg(step, "phase"),
                            ExtractRoutes.extraOf(step));
                    continue;
                }
                assertThat(step.path("op").asText()).as("progress.%s 的未知算子", name).isEqualTo("get");
                assertGet(name, step, registry.get(ExtractRoutes.arg(step, "jobId")), base);
            }
            ExtractRoutes.markCovered("progress", name);
        }
        clock.system();
        ExtractRoutes.assertStepOrder("progress", executed);
    }

    private void assertGet(String name, JsonNode step, ObjectNode actual, long base) {
        JsonNode expected = step.get("result");
        String actualResult = actual == null ? "null" : Json.write(actual);
        assertThat(actualResult)
                .as("progress.%s：get(%s) 的返回值", name, step.path("jobId"))
                .isEqualTo(expected.isNull() ? "null" : expected.asText());
        if (actual == null) {
            assertThat(step.get("keys").isNull()).as("progress.%s：查不到时 keys 记 null", name).isTrue();
            assertThat(step.get("updatedAtOffset").isNull())
                    .as("progress.%s：查不到时 updatedAtOffset 记 null", name).isTrue();
            return;
        }
        List<String> expectedKeys = new ArrayList<>(ExtractRoutes.stringList(step.path("keys").asText()));
        expectedKeys.removeAll(UNDEFINED_KEYS.getOrDefault(name, List.of()));
        assertThat(ExtractRoutes.keysOf(actual))
                .as("progress.%s：Object.assign 的键序（台账 #172 剔掉 undefined 键）", name)
                .containsExactlyElementsOf(expectedKeys);
        // updatedAt 是 Date.now() 的毫秒数：golden 折成「相对 base 的偏移」，用错时钟会红
        assertThat(actual.get("updatedAt").asLong() - base)
                .as("progress.%s：updatedAtOffset", name)
                .isEqualTo((long) step.path("updatedAtOffset").asDouble());
    }

    @Test
    @DisplayName("30 分钟 TTL 与默认 phase 取自 Node 常量，改动会红")
    void constantsMatchGolden() {
        assertThat(ExtractProgressRegistry.TTL_MILLIS).isEqualTo(ExtractRoutes.progressTtlMs());
        assertThat(ExtractProgressRegistry.TTL_MILLIS).isEqualTo(30L * 60 * 1000);
        assertThat(ExtractProgressRegistry.DEFAULT_PHASE).isEqualTo("extracting");
        assertThat(ExtractProgressRegistry.CORE_KEYS)
                .containsExactly("completed", "total", "phase", "updatedAt");
    }

    @Test
    @DisplayName("数字键归一：JS 的 123 与 123.0 是同一个 Number，Jackson 的 IntNode/DoubleNode 却不是")
    void numericJobIdsAreTheSameMapKey() {
        TestClock clock = new TestClock();
        clock.fix(ExtractRoutes.progressBase());
        ExtractProgressRegistry registry = new ExtractProgressRegistry(clock);
        // Node 侧 Map 走 SameValueZero：set(123) 之后 get(123.0) 命中、get('123') 不命中。
        // Jackson 的 IntNode(123) / LongNode(123) / DoubleNode(123.0) 互不相等，
        // 所以键要先折成 DoubleNode——golden 只用到 IntNode，这条得单独钉
        registry.set(DoubleNode.valueOf(123d), Json.read("1"), Json.read("2"), null, null);
        assertThat(registry.get(IntNode.valueOf(123))).as("同一个数字的不同 Jackson 表示").isNotNull();
        assertThat(registry.get(LongNode.valueOf(123L))).as("同上").isNotNull();
        assertThat(registry.get(TextNode.valueOf("123"))).as("字符串键与数字键是两个键").isNull();
        assertThat(registry.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("get 返回的是**存进去的那个引用**：Node 就是这样，进度条要读中间态")
    void getReturnsTheStoredReference() {
        TestClock clock = new TestClock();
        clock.fix(ExtractRoutes.progressBase());
        ExtractProgressRegistry registry = new ExtractProgressRegistry(clock);
        registry.set("job", Json.read("1"), Json.read("2"), null, null);
        ObjectNode first = registry.get("job");
        first.put("completed", 9);
        assertThat(registry.get("job").get("completed").asInt())
                .as("不做防御性拷贝：改了返回值就是改了表里的记录").isEqualTo(9);
        assertThat(registry.size()).isEqualTo(1);
    }
}

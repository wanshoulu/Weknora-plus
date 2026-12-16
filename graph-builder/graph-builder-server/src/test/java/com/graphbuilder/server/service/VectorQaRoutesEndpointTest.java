package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.parity.VectorQaRoutesGolden;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code /api/vector-qa/*} 的 <b>19 个端点 + 路由骨架 + 两条作业队列</b>，
 * 逐例对齐 {@code parity/dump-vectorqa.js --routes-out} 在 Node 版真实路由上的实跑输出
 * （L 段 182 例：读面 93 / 写面 89；状态码 200×108 / 400×27 / 404×22 / 409×17 /
 * 413×2 / 204×2 / 500×2 / 交回宿主×2）。
 *
 * <p><b>为什么是一个类而不像别的段那样按端点拆开</b>：L 段的用例之间有一处
 * <b>刻意的状态继承</b>——生成器的 {@code rtEmbed}（假 embedding 服务）是模块级变量，
 * {@code rtCase} 只重置 {@code rtSpawn} 与 {@code rtLogs}，于是「一条没装假件的用例」
 * 会继承上一条的调用记录与 spec（{@code bodyOver20MbIs413} 明明没碰 embedding，
 * {@code sideEffects.embed} 却是 {@code [{"op":"status"}]}，就是这么来的）。
 * 这个继承<b>是 golden 的一部分</b>，Java 侧照抄 ⇒ 182 例必须按 golden 的插入序、
 * 在同一个 JVM 里连着跑。拆成两个类，JUnit 不保证类间顺序，第 94 例继承到的状态就不对了。
 * 读 / 写的划分改由 {@link VectorQaRoutesGolden#READ_CASES} 与
 * {@link VectorQaRoutesGolden#WRITE_CASES} 两份<b>写死的名单</b>表达，
 * 由 {@link VectorQaRoutesGolden#assertPartition()} 双向守卫。
 *
 * <p><b>回放而不是重述</b>：每条用例的 {@code args.script} 是生成器里 {@code ctx.*}
 * 助手被调用时的副产品（不是手写的第二份真相），{@link VectorQaRoutesGolden.Harness}
 * 照着它一句一句重放（同一套 op 词汇表、同一套假件语义），最后拿 {@code final:true}
 * 那一步的 11 + N 个观测键逐字比。生成器改了用例 ⇒ 脚本变 ⇒ 这里不可能「照旧绿」。
 *
 * <p>状态码 / 文案 / 键序 / 落盘文件清单 / 队列状态 / 子进程信号面全在观测面里，
 * 分块口径见 {@link VectorQaRoutesGolden} 的类注释与 docs/03 §3.39。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("向量质检路由：/api/vector-qa/* 的 182 个场景（19 个端点 + 路由骨架 + 两条队列）")
class VectorQaRoutesEndpointTest {

    @Test
    @Order(1)
    @DisplayName("golden 的计数、批次号、语料字节数与「每例恰好一个 final observe」")
    void goldenShape() {
        VectorQaRoutesGolden.assertTotal();
    }

    @Test
    @Order(2)
    @DisplayName("读 93 / 写 89 两份名单不相交，且并集与 golden 的键序逐一相同")
    void partition() {
        VectorQaRoutesGolden.assertPartition();
    }

    @Test
    @Order(3)
    @DisplayName("语料指纹：sheets / config / uniqueTexts / ids 在 Java 侧重算一遍")
    void fixture() {
        VectorQaRoutesGolden.assertFixture();
    }

    @Test
    @Order(4)
    @DisplayName("93 条机械抽取串逐字比对（Node 侧改了常量或文案就红）")
    void sources() {
        VectorQaRouteSources.assertSources();
    }

    /**
     * 182 例按 golden 的插入序回放。
     *
     * <p>用 {@link TestFactory} 而不是 182 个 {@code @Test}：名字直接取自 golden 的键，
     * 于是「生成器加了一例而 Java 没认领」会红在 {@link #guardCovered()} 上，
     * 而不是红在「编译期少写了一个方法」这种看不见的地方。
     */
    @TestFactory
    @Order(5)
    @DisplayName("L 段 182 例")
    List<DynamicTest> routes() {
        List<DynamicTest> tests = new ArrayList<>();
        for (String name : VectorQaRoutesGolden.names()) {
            tests.add(DynamicTest.dynamicTest(name, () -> VectorQaRoutesGolden.assertCase(name)));
        }
        return tests;
    }

    // ── Java-only 守卫（批次 V8 的反向验证逼出来的两处断言缺口）──

    /**
     * {@code V8-S07}：{@code intParam} 的 {@code || value.isEmpty()} 那一支在**当前两个调用点**上
     * 是冗余的（{@code low} 都是 1，而 {@code Number('') === 0 < 1} ⇒ 早就回落了），
     * 但它是 {@code VectorQaService.intParam} 的 javadoc 明写的契约
     * （「{@code null} / {@code ''} 单独判」）⇒ 这里把它单独钉住，
     * 免得日后有人把 {@code low} 改成 0 时静默分叉。
     */
    @Test
    @Order(6)
    @DisplayName("Java-only：intParam 的空串单独判 ⇒ 回落缺省（Number('') === 0 会把缺省吃掉）")
    void intParamFoldsEmptyStringToFallback() {
        assertThat(VectorQaService.intParam("", 5, 0, 10)).isEqualTo(5);
        assertThat(VectorQaService.intParam(null, 5, 0, 10)).isEqualTo(5);
        assertThat(VectorQaService.intParam("0", 5, 0, 10)).as("`0` 落在 [0,10] 内 ⇒ 不回落").isEqualTo(0);
        assertThat(VectorQaService.intParam("999", 50, 1, 500)).as("越界**回落缺省**、不钳到边界").isEqualTo(50);
    }

    /**
     * {@code V8-S15}：{@code taskListItem} 的 {@code actualDim || null}。
     * L 段那 4 处 {@code "actualDim":null} 走的全是「键**缺席**」那条路
     * （{@code startEmbed} 写的 embedding 里没有 {@code actualDim}），
     * 而缺席时 {@code falsyToNull(null)} 与 {@code set(k, null)} 同样写出 {@code null}
     * ⇒ 语料照不到「键**在**、值是假值」那一支。这里补上。
     */
    @Test
    @Order(7)
    @DisplayName("Java-only：taskListItem 的 embedding.actualDim 走 `|| null` ⇒ 假值折成 null 而键仍在")
    void taskListItemFoldsFalsyActualDimToNull() {
        ObjectNode embedding = Json.obj();
        embedding.put("provider", "qwen");
        embedding.put("model", "m");
        embedding.put("actualDim", 0);
        ObjectNode task = Json.obj();
        task.set("embedding", embedding);

        JsonNode shown = VectorQaService.taskListItem(task).path("embedding");
        assertThat(shown.has("actualDim")).as("`|| null` 不是删键 ⇒ 键**仍在**").isTrue();
        assertThat(shown.get("actualDim").isNull()).as("0 是假值 ⇒ 折成 null").isTrue();

        embedding.put("actualDim", 3);
        assertThat(VectorQaService.taskListItem(task).path("embedding").path("actualDim").asInt())
                .as("真值原样保留").isEqualTo(3);
    }

    @AfterAll
    static void guardCovered() {
        VectorQaRoutesGolden.assertCovered();
    }
}

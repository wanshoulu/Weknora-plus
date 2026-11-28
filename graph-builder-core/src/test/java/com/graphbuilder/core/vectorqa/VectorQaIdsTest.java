package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertSources;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.rel;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A1 段：{@code ids} 31 例 —— 两个 ID 正则、{@code newId}、{@code sha256}、数据根。
 *
 * <p>这 31 例里最要紧的是<b>四条换行相关的拒绝</b>（{@code …RejectsTrailingNewline} /
 * {@code …TrailingCrLf} / {@code …LeadingNewline} / {@code validSubIdRejectsTrailingNewline}）：
 * {@link VectorQaStore#taskDir} 直接把 ID 拼进数据根，放过一个带尾换行的 ID 就等于让
 * {@code Files.createDirectories(root.resolve(id))} 走出数据根。Java 侧因此写 {@code \z}
 * 而不是照抄 Node 的 {@code $}——两者在 {@code matches()} 下<b>等价</b>（{@code matches()}
 * 要求吃满整串，零宽的 {@code $} 吃不掉那个 {@code \n}），分家的是 {@code find()}，
 * 所以 {@link #trailingNewlineIsRejected()} 两种口径都断言（台账 #174 同类的正则语义差）。
 *
 * <p>三条 {@code …RejectsNonString*}：Node 靠 {@code typeof id === 'string'} 挡掉数字/对象，
 * Java 的签名是 {@code String}，非串在编译期就不可达 ⇒ 这里传 {@code null} 断言同样返回
 * {@code false}（口径一致：不是字符串就不是合法 ID，<b>不</b>抛）。
 *
 * <p>{@code dataRootHonoursEnv} 在 Node 侧钉的是「{@code VECTOR_QA_DATA_DIR} 生效」；
 * Java 的 core <b>不读环境变量</b>，数据根是构造参数（宿主在 server 侧把
 * {@code vector-qa.data-dir} 注进来），所以这一例断言的是「注入的根就是实际落盘的根」。
 */
@DisplayName("vector-qa 存储层 A1：ID 正则 / newId / sha256（31 例）")
class VectorQaIdsTest {

    private static final String SECTION = "ids";

    /** 表驱动的 20 条：入参只有 {@code id}，产物是 {@code {validTaskId, validSubId}}。 */
    private static final List<String> SHAPE_CASES = List.of(
            "validTaskIdAcceptsCanonical",
            "validTaskIdRejectsRunIdShape",
            "validTaskIdRejectsTestsetIdShape",
            "validTaskIdRejectsShortTimestamp",
            "validTaskIdRejectsLongTimestamp",
            "validTaskIdRejectsUppercaseHex",
            "validTaskIdRejectsNonHexTail",
            "validTaskIdRejectsShortTail",
            "validTaskIdRejectsTraversal",
            "validTaskIdRejectsEmbeddedTraversal",
            "validTaskIdRejectsTrailingNewline",
            "validTaskIdRejectsTrailingCrLf",
            "validTaskIdRejectsLeadingNewline",
            "validTaskIdRejectsEmpty",
            "validTaskIdRejectsFullWidthDigits",
            "validSubIdAcceptsRunId",
            "validSubIdAcceptsTestsetId",
            "validSubIdRejectsTaskId",
            "validSubIdRejectsDoublePrefix",
            "validSubIdRejectsTrailingNewline");

    /** 非字符串入参的 3 条（Java 侧一律以 {@code null} 表达）。 */
    private static final List<String> NON_STRING_CASES = List.of(
            "validTaskIdRejectsNonStringNumber",
            "validTaskIdRejectsNonStringNull",
            "validTaskIdRejectsNonStringObject");

    @TempDir
    Path tempDir;

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
    }

    /** {@code {validTaskId, validSubId}} 的产物（非串入参按 null 走）。 */
    private ObjectNode validity(String name) {
        JsonNode id = args(SECTION, name).path("id");
        String value = id.isTextual() ? id.asText() : null;
        ObjectNode out = Json.obj();
        out.put("validTaskId", VectorQaIds.validTaskId(value));
        out.put("validSubId", VectorQaIds.validSubId(value));
        return out;
    }

    @Test
    @DisplayName("两个正则的 20 种形状：任务 ID 带 vq- 前缀、子 ID 可带 ts-，两者互不通用")
    void idShapes() {
        SHAPE_CASES.forEach(name -> assertCase(SECTION, name, validity(name)));
    }

    @Test
    @DisplayName("收尾换行一律拒绝：\\z 与 $ 在 matches() 下等价、在 find() 下分家（防路径穿越）")
    void trailingNewlineIsRejected() {
        List.of("validTaskIdRejectsTrailingNewline", "validTaskIdRejectsTrailingCrLf",
                "validSubIdRejectsTrailingNewline").forEach(name -> {
            String id = args(SECTION, name).path("id").asText();
            assertThat(id).as("%s 的入参确实带尾换行", name).endsWith("\n");
            assertThat(VectorQaIds.validTaskId(id)).isFalse();
            assertThat(VectorQaIds.validSubId(id)).isFalse();
        });
        // 前置换行同样拒绝：JS 的 ^ 在无 m 标志下只认串首，Java 的 ^ 也一样（这一条两侧同宽）
        assertThat(VectorQaIds.validTaskId(args(SECTION, "validTaskIdRejectsLeadingNewline")
                .path("id").asText())).isFalse();
        // find() 口径：换成 $ 收尾的话这三条会命中（零宽断言不需要吃掉 \n），\z 不会。
        // 这一段就是把「\z 改回 $」这个改动钉死的反向验证。
        assertThat(VectorQaIds.TASK_ID.matcher("vq-1793850544563-89f23f\n").find())
                .as("TASK_ID 用 find() 也不能放过尾换行").isFalse();
        assertThat(VectorQaIds.SUB_ID.matcher("1793850544563-89f23f\n").find())
                .as("SUB_ID 同理").isFalse();
        assertThat(VectorQaIds.TASK_ID.matcher("vq-1793850544563-89f23f").find())
                .as("合法 ID 用 find() 仍要命中").isTrue();
    }

    @Test
    @DisplayName("非字符串入参：不抛、返回 false（Node 靠 typeof 挡，Java 靠签名挡）")
    void nonStringIds() {
        NON_STRING_CASES.forEach(name -> assertCase(SECTION, name, validity(name)));
        NON_STRING_CASES.forEach(name ->
                assertThat(args(SECTION, name).path("kind").asText()).as("%s 的 typeof", name).isNotEmpty());
    }

    @Test
    @DisplayName("newId：prefix + 13 位毫秒 + '-' + 6 位小写十六进制（时钟与随机源都钉死）")
    void newIdFormat() {
        List.of("newIdTaskPrefix", "newIdTestsetPrefix", "newIdRunHasNoPrefix")
                .forEach(name -> assertCase(SECTION, name, newId(name)));
        ObjectNode matched = newId("newIdMatchesTaskIdRe");
        String id = matched.get("id").asText();
        matched.put("validTaskId", VectorQaIds.validTaskId(id));
        matched.put("validSubId", VectorQaIds.validSubId(id));
        assertCase(SECTION, "newIdMatchesTaskIdRe", matched);
        assertThat(VectorQaIds.validTaskId(id)).as("vq- 前缀的 ID 过 TASK_ID_RE").isTrue();
        assertThat(VectorQaIds.validSubId(id)).as("但过不了 SUB_ID_RE（两者互不通用）").isFalse();
        // runId 没有前缀（newId('')），却仍要过 SUB_ID_RE —— 这个不对称是 Node 的既有口径
        String runId = newId("newIdRunHasNoPrefix").get("id").asText();
        assertThat(VectorQaIds.validSubId(runId)).as("无前缀的 runId 也是合法子 ID").isTrue();
        assertThat(VectorQaIds.validTaskId(runId)).as("但不是合法任务 ID").isFalse();
    }

    private ObjectNode newId(String name) {
        String prefix = args(SECTION, name).path("prefix").asText();
        byte[] random = {VectorQaGolden.RANDOM_BYTE, VectorQaGolden.RANDOM_BYTE, VectorQaGolden.RANDOM_BYTE};
        ObjectNode out = Json.obj();
        out.put("id", VectorQaIds.newId(prefix, VectorQaGolden.FIXED_MILLIS, random));
        return out;
    }

    @Test
    @DisplayName("newId 的纯函数版：随机字节不是 3 个就抛（Node 的 toString('hex') 恒产 6 字符）")
    void newIdRejectsWrongRandomLength() {
        // Node 侧长度恒为 3（crypto.randomBytes(3)），Java 把它开成参数就必须自己守：
        // 长度一变，ID 尾巴就不是 6 位十六进制，TASK_ID_RE 立刻不匹配 ⇒ 任务目录凭空「消失」
        assertThatThrownBy(() -> VectorQaIds.newId("vq-", VectorQaGolden.FIXED_MILLIS, new byte[]{1, 2}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("随机字节必须是 3 个");
        assertThatThrownBy(() -> VectorQaIds.newId("vq-", VectorQaGolden.FIXED_MILLIS, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(VectorQaIds.newId(null, VectorQaGolden.FIXED_MILLIS,
                new byte[]{VectorQaGolden.RANDOM_BYTE, VectorQaGolden.RANDOM_BYTE, VectorQaGolden.RANDOM_BYTE}))
                .as("prefix 为 null 时按空串处理，与 JS 的模板串把 undefined 写成 'undefined' 不同——"
                        + "调用方一律显式传前缀（runId 传空串）")
                .isEqualTo("1794358923456-ababab");
    }

    @Test
    @DisplayName("sha256：小写十六进制，文本按 UTF-8 编码，字节数组原样")
    void sha256() {
        for (String name : List.of("sha256OfEmpty", "sha256OfUtf8Text")) {
            ObjectNode out = Json.obj();
            out.put("sha256", VectorQaIds.sha256Hex(args(SECTION, name).path("text").asText()));
            assertCase(SECTION, name, out);
        }
        JsonNode bytes = args(SECTION, "sha256OfBinaryBytes").path("bytes");
        byte[] raw = new byte[bytes.size()];
        for (int index = 0; index < raw.length; index++) {
            raw[index] = (byte) bytes.get(index).asInt();
        }
        ObjectNode out = Json.obj();
        out.put("sha256", VectorQaIds.sha256Hex(raw));
        assertCase(SECTION, "sha256OfBinaryBytes", out);
        // 与文本口径一致：UTF-8 字节 == String.getBytes(UTF_8)
        assertThat(VectorQaIds.sha256Hex("功能ID".getBytes(StandardCharsets.UTF_8)))
                .isEqualTo(VectorQaIds.sha256Hex("功能ID"));
    }

    @Test
    @DisplayName("数据根：注入的根就是实际落盘的根（Node 侧是 VECTOR_QA_DATA_DIR）")
    void dataRootIsInjected() throws IOException {
        VectorQaStore store = VectorQaGolden.store(tempDir);
        ObjectNode out = Json.obj();
        out.put("root", rel(tempDir, store.root()));
        assertCase(SECTION, "dataRootHonoursEnv", out);

        ObjectNode task = store.createTask(new VectorQaStore.NewTask(
                "a.xlsx", "x".getBytes(StandardCharsets.UTF_8), Json.arr(), null, null, null, null));
        Path dir = store.taskDir(task.get("taskId").asText());
        assertThat(dir.getParent()).as("任务目录直接落在注入的根下").isEqualTo(tempDir);
        assertThat(Files.isRegularFile(VectorQaStore.taskFile(dir))).isTrue();
    }

    @Test
    @DisplayName("机械抽取的 11 条 Node 源码串 + Java 侧对应量（A 段 6 条 + D 段 5 条）")
    void nodeSourceExpressions() {
        assertSources();
        VectorQaGolden.assertTotal();
        // 正则的宽度必须与 Node 一致：13 位时间戳 + 6 位小写十六进制
        ArrayNode samples = Json.arr();
        samples.add("vq-1793850544563-89f23f").add("ts-1793850544563-89f23f").add("1793850544563-89f23f");
        assertThat(VectorQaIds.validTaskId(samples.get(0).asText())).isTrue();
        assertThat(VectorQaIds.validSubId(samples.get(1).asText())).isTrue();
        assertThat(VectorQaIds.validSubId(samples.get(2).asText())).isTrue();
        assertThat(VectorQaIds.validTaskId(samples.get(2).asText())).isFalse();
    }
}

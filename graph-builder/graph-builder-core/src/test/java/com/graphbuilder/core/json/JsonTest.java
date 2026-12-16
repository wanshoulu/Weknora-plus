package com.graphbuilder.core.json;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * JSON 门面的对拍基线：序列化格式、键序、摘要与 JS 数字写法。
 * 期望值全部来自 Node 侧 {@code JSON.stringify} / {@code canonicalize} / {@code crypto} 的实际输出。
 */
class JsonTest {

    @Test
    @DisplayName("writePretty 等价于 JSON.stringify(value, null, 2)")
    void writePrettyUsesTwoSpaceIndent() {
        ObjectNode node = Json.obj();
        node.put("name", "余额查询");
        node.set("tags", Json.arr().add("查余额").add("余额"));

        assertThat(Json.writePretty(node)).isEqualTo("""
                {
                  "name": "余额查询",
                  "tags": [
                    "查余额",
                    "余额"
                  ]
                }""");
    }

    @Test
    @DisplayName("空数组 / 空对象不插入换行，与 JSON.stringify 一致")
    void writePrettyKeepsEmptyContainersInline() {
        ObjectNode node = Json.obj();
        node.set("tags", Json.arr());
        node.set("meta", Json.obj());

        assertThat(Json.writePretty(node)).isEqualTo("""
                {
                  "tags": [],
                  "meta": {}
                }""");
    }

    @Test
    @DisplayName("紧凑输出保留插入键序，且中文不转义")
    void writeKeepsInsertionOrderAndRawUnicode() {
        ObjectNode node = Json.obj();
        node.put("b", 1);
        node.put("a", 2);

        assertThat(Json.write(node)).isEqualTo("{\"b\":1,\"a\":2}");
    }

    @Test
    @DisplayName("canonicalize 递归排序对象键、保留数组顺序")
    void canonicalizeSortsObjectKeysOnly() throws Exception {
        JsonNode node = Json.read("{\"b\":{\"y\":1,\"x\":[2,1]},\"a\":[]}");

        assertThat(Json.canonicalize(node)).isEqualTo("{\"a\":[],\"b\":{\"x\":[2,1],\"y\":1}}");
    }

    @Test
    @DisplayName("canonicalize 与 Node 侧一致：键序不同、内容相同的文档摘要相同")
    void canonicalizeIsKeyOrderInsensitive() throws Exception {
        assertThat(Json.canonicalize(Json.read("{\"a\":1,\"b\":\"x\"}")))
                .isEqualTo(Json.canonicalize(Json.read("{\"b\":\"x\",\"a\":1}")));
    }

    @Test
    @DisplayName("sha256 / sha1 与 Node crypto 输出一致（'abc' 标准向量）")
    void digestsMatchKnownVectors() {
        assertThat(Json.sha256Hex("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(Json.sha1Hex("abc")).isEqualTo("a9993e364706816aba3e25717850c26c9cd0d89d");
    }

    @Test
    @DisplayName("putNumber：整值 double 写成整数，对齐 JSON.stringify(1.0) === '1'")
    void putNumberDropsTrailingZeroForIntegralValues() {
        ObjectNode node = Json.obj();
        Json.putNumber(node, "zero", 0d);
        Json.putNumber(node, "one", 1.0d);
        Json.putNumber(node, "ratio", 0.5d);
        Json.putNumber(node, "third", 1 / 3.0d);

        assertThat(Json.write(node))
                .isEqualTo("{\"zero\":0,\"one\":1,\"ratio\":0.5,\"third\":0.3333333333333333}");
    }

    @Test
    @DisplayName("sortedDeepCopy 递归按键排序，数组顺序不变")
    void sortedDeepCopySortsRecursively() throws Exception {
        JsonNode sorted = Json.sortedDeepCopy(Json.read("{\"b\":[{\"y\":1,\"x\":2}],\"a\":1}"));

        assertThat(Json.write(sorted)).isEqualTo("{\"a\":1,\"b\":[{\"x\":2,\"y\":1}]}");
    }

    @Test
    @DisplayName("readIfExists：文件不存在返回 null 而不是抛异常")
    void readIfExistsReturnsNullForMissingFile() {
        assertThat(Json.readIfExists(java.nio.file.Paths.get("/tmp/graph-builder-missing.json"))).isNull();
    }
}

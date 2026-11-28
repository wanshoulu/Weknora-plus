package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B 段：断点缓存键 {@code buildExtractDigest}（21 例 + 3 条结论）。
 *
 * <p>摘要是<b>续跑的唯一凭据</b>：算窄了会把上一轮别的文档的块结果接到这一轮，算宽了则每次重跑
 * 都全量重烧模型。golden 逐例钉住四段入参的 {@code String()} 口径与三个「敏感性」结论：
 * <ul>
 *   <li>{@code chunkMode || 'sent'}：{@code undefined / null / ''} 三个假值都落到默认策略
 *       （于是 {@code defaultChunkMode} / {@code nullChunkMode} / {@code emptyChunkMode} 三条摘要相同），
 *       而 {@code 'rows2'} 必须不同——这就是「分块策略变更后旧缓存必须失效」的实现方式；</li>
 *   <li>{@code String(asset)}：对象是 {@code "[object Object]"}、{@code null} 是 {@code "null"}、
 *       {@code undefined} 是 {@code "undefined"}（<b>不是空串</b>）——三者在 Java 侧都走
 *       {@code JsonValues.jsString}，就地重写必错；</li>
 *   <li>{@code maxChunks} 段夹在中间，所以 {@code pipeCollisionSame} 的结论是<b>不相等</b>：
 *       {@code asset='a|10'} 与 {@code chunkMode='sent|10|x'} 拼出的串错位了。</li>
 * </ul>
 */
@DisplayName("断点缓存键：buildExtractDigest 的 21 个用例")
class ExtractDigestTest {

    @AfterAll
    static void guard() {
        ExtractGolden.assertSectionSize("digest");
        ExtractGolden.assertSectionCovered("digest");
    }

    private void assertCase(String name) {
        JsonNode record = ExtractGolden.record("digest", name);
        String actual = ExtractDigests.build(
                ExtractGolden.arg(record, "asset"),
                ExtractGolden.arg(record, "content"),
                ExtractGolden.arg(record, "maxChunks"),
                ExtractGolden.arg(record, "chunkMode"));
        assertThat(actual).as("digest.%s：sha1 十六进制", name).isEqualTo(record.path("digest").asText());
        assertThat(actual).as("digest.%s：长度", name).hasSize(record.path("length").asInt());
        // stable 是「同参两次调用结果相同」——纯函数性质，Node 侧算了，Java 侧同样验一遍
        String again = ExtractDigests.build(
                ExtractGolden.arg(record, "asset"),
                ExtractGolden.arg(record, "content"),
                ExtractGolden.arg(record, "maxChunks"),
                ExtractGolden.arg(record, "chunkMode"));
        assertThat(actual.equals(again)).as("digest.%s：stable", name)
                .isEqualTo(record.path("stable").asBoolean());
        ExtractGolden.markCovered("digest", name);
    }

    @Test
    @DisplayName("chunkMode 的假值回落：undefined / null / '' 都是 'sent'，rows2 必须不同")
    void chunkModeDefaulting() {
        List.of("basic", "defaultChunkMode", "explicitRows2", "nullChunkMode", "emptyChunkMode")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("asset 段的 String() 口径：数字 / 对象 / 布尔 / null / undefined")
    void assetShapes() {
        List.of("numberAsset", "objectAsset", "booleanAsset", "nullAsset", "undefinedAsset")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("content 段的 String() 口径：undefined / null / 数字 / 对象 / emoji")
    void contentShapes() {
        List.of("undefinedContent", "nullContent", "numberContent", "objectContent", "unicodeContent")
                .forEach(this::assertCase);
    }

    @Test
    @DisplayName("maxChunks 段：字符串 '10'、小数 12.7、undefined 三种形态各自成键")
    void maxChunksShapes() {
        List.of("stringMaxChunks", "floatMaxChunks", "undefinedMaxChunks").forEach(this::assertCase);
    }

    @Test
    @DisplayName("全空入参与分隔符碰撞：'|' 拼串的两组入参不相等（maxChunks 段夹在中间）")
    void emptyAndPipeCollision() {
        List.of("emptyAll", "pipeCollisionA", "pipeCollisionB").forEach(this::assertCase);
        assertThat(ExtractGolden.flag("digest", "pipeCollisionSame"))
                .as("digest.pipeCollisionSame：Node 侧算出的碰撞结论").isFalse();
        ExtractGolden.markCovered("digest", "pipeCollisionSame");
    }

    @Test
    @DisplayName("敏感性结论：换块数上限或换分块策略都必须换 digest，否则续跑会拿旧块结果")
    void sensitivityFlags() {
        assertThat(ExtractGolden.flag("digest", "maxChunksSensitive"))
                .as("digest.maxChunksSensitive").isTrue();
        assertThat(ExtractGolden.flag("digest", "chunkModeSensitive"))
                .as("digest.chunkModeSensitive").isTrue();
        // 结论不是空话：Java 侧真的重算一遍这两对摘要，确认差异来自实现而不是生成器
        assertThat(ExtractDigests.build("asset-a", "x", 10, "sent"))
                .isNotEqualTo(ExtractDigests.build("asset-a", "x", 11, "sent"));
        assertThat(ExtractDigests.build("asset-a", "x", 10, "sent"))
                .isNotEqualTo(ExtractDigests.build("asset-a", "x", 10, "rows2"));
        ExtractGolden.markCovered("digest", "maxChunksSensitive");
        ExtractGolden.markCovered("digest", "chunkModeSensitive");
    }
}

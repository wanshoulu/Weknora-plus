package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

/**
 * 抽取断点缓存的键 {@code buildExtractDigest}，对应 {@code routes/org-graph.js:880}。
 *
 * <pre>
 * sha1( String(asset) + '|' + String(maxChunks) + '|' + String(chunkMode || 'sent') + '|' + String(content) )
 * </pre>
 *
 * <p>同一份内容 + 同一个块数上限 + 同一种分块策略才算同一个抽取任务，命中缓存后只补未完成 / 失败的块。
 * <b>{@code chunkMode} 必须入摘要</b>：分块策略变更（如 CSV 行边界对齐）后旧缓存里的块内容与新的
 * 块边界不再对应，续跑会把上一轮的结果错接到这一轮，因此策略一变摘要就得跟着变。
 *
 * <p>四段都用 JS 的 {@code String()} 口径（{@link JsonValues#jsString}）：{@code undefined} →
 * {@code "undefined"}（不是空串）、{@code null} → {@code "null"}、对象 → {@code "[object Object]"}、
 * 数组按 {@code join} 展开。于是 {@code asset} 传整个资产对象时摘要恒定——Node 侧调用点传的
 * 就是 {@code a.assetId}，但函数本身不挑形态。
 *
 * <p><b>分隔符碰撞是已知的、Node 侧就存在的性质</b>：{@code asset='a|10'} 与
 * {@code chunkMode='sent|10|x'} 会让两份不同入参拼出同一个待摘要串。golden 的
 * {@code pipeCollisionA} / {@code pipeCollisionB} / {@code pipeCollisionSame} 三例把它钉住
 * （结论是<b>不相等</b>：{@code maxChunks} 那一段夹在中间，两种拼法错位）。
 * 资产 ID 的字符集不含 {@code |}（{@code ASSET_ID_INVALID} 挡住），所以实际打不中。
 */
public final class ExtractDigests {

    /** Node: {@code chunkMode || 'sent'}——按句子边界分块是默认策略。 */
    static final String DEFAULT_CHUNK_MODE = "sent";

    private static final String SEPARATOR = "|";

    private ExtractDigests() {
    }

    /**
     * JS 保真版：四个入参都是原始 JS 值（{@code null} / {@code MissingNode} 表示 {@code undefined}）。
     *
     * @return 40 位小写十六进制 sha1
     */
    public static String build(JsonNode asset, JsonNode content, JsonNode maxChunks, JsonNode chunkMode) {
        String mode = JsonValues.truthy(chunkMode) ? JsonValues.jsString(chunkMode) : DEFAULT_CHUNK_MODE;
        return Json.sha1Hex(JsonValues.jsString(asset) + SEPARATOR
                + JsonValues.jsString(maxChunks) + SEPARATOR
                + mode + SEPARATOR
                + JsonValues.jsString(content));
    }

    /** 路由 / 缓存层用的便捷重载（{@code assetId} 与 {@code content} 都已是字符串）。 */
    public static String build(String assetId, String content, int maxChunks, String chunkMode) {
        return build(TextNode.valueOf(assetId), TextNode.valueOf(content),
                DoubleNode.valueOf(maxChunks), chunkMode == null ? null : TextNode.valueOf(chunkMode));
    }
}

package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * G 段的<b>投影解析器</b>：把 {@code "summary.looColumns[0].coverage"} 这样的点路径解析成节点。
 *
 * <p>与生成器 {@code parity/dump-vectorqa.js} 里那个 {@code resolve} <b>逐字同语义</b>：
 * 按 {@code .} 分段，每段是「字段名 + 零个或多个 {@code [n]}」，先取字段再逐层取下标。
 * 数组上的<b>纯数字字段名</b>（{@code details.oos.0}）也认，与 JS 的 {@code arr['0']} 同口径。
 * golden 的 {@code checks} 段有 14 例记的是投影而不是全量，两侧必须解析到同一个节点，
 * 否则「Java 多算了一个键」这类漂移会被投影本身盖住。
 *
 * <p>⚠ 路径写错（既不是字段名也不是下标）与中途断链都<b>直接抛</b>，刻意不做
 * 「取不到就返回 null」的兜底：兜住会让拼错的路径静默变成「两侧都是 null ⇒ 绿」。
 */
final class JsonPaths {

    private static final Pattern SEGMENT = Pattern.compile("^([^\\[]*)((\\[\\d+\\])*)$");
    private static final Pattern INDEX = Pattern.compile("\\d+");

    private JsonPaths() {
    }

    static JsonNode resolve(JsonNode root, String path) {
        JsonNode current = root;
        for (String segment : path.split("\\.")) {
            Matcher matcher = SEGMENT.matcher(segment);
            if (!matcher.matches()) {
                throw new IllegalArgumentException("投影路径写错了：" + path);
            }
            String field = matcher.group(1);
            if (!field.isEmpty()) {
                JsonNode next = current.get(field);
                if (next == null && current.isArray() && INDEX.matcher(field).matches()) {
                    // JS 的 `arr['0']` 与 `arr[0]` 是同一个格子 ⇒ 生成器的 `resolve` 允许
                    // 纯数字字段名（J 段的 `details.oos.0` 就是这么写的）；G 段用的是 `[0]` 那一路
                    next = current.get(Integer.parseInt(field));
                }
                if (next == null) {
                    throw new IllegalArgumentException("投影路径断了（没有字段 " + field + "）：" + path);
                }
                current = next;
            }
            Matcher indices = INDEX.matcher(matcher.group(2));
            while (indices.find()) {
                JsonNode next = current.get(Integer.parseInt(indices.group()));
                if (next == null) {
                    throw new IllegalArgumentException("投影路径断了（下标越界 " + segment + "）：" + path);
                }
                current = next;
            }
        }
        return current;
    }

    /** 一批路径 → 数组（{@code pick} 投影的产物形状）。 */
    static ArrayNode pick(JsonNode root, JsonNode paths) {
        ArrayNode out = com.graphbuilder.core.json.Json.arr();
        for (JsonNode path : paths) {
            out.add(resolve(root, path.asText()));
        }
        return out;
    }

    /** 一批路径 → 键序数组的数组（{@code keys} 投影的产物形状）。 */
    static ArrayNode keys(JsonNode root, JsonNode paths) {
        ArrayNode out = com.graphbuilder.core.json.Json.arr();
        for (JsonNode path : paths) {
            out.add(VectorQaGolden.keyOrder(resolve(root, path.asText())));
        }
        return out;
    }
}

package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * 向量文件 {@code vectors.f32} + 索引 {@code vectors.index.json} 的编解码，
 * 对应 Node {@code tools/vector-qa/store.js} 的 {@code writeVectors} / {@code readVectors}。
 *
 * <p>格式（方案 v0.3 §5.5）：<b>Float32 小端序</b>按行连续存放，行序 = {@code texts} 的下标序；
 * 索引是 {@code {dim, count, texts}}（三个键，顺序也固定）。
 *
 * <p>三条不能改的口径：
 * <ul>
 *   <li><b>端序</b>：Node 用 {@code buf.writeFloatLE}，Java 必须
 *       {@link ByteOrder#LITTLE_ENDIAN}——写反了不会报错，只会让所有余弦变成噪声；</li>
 *   <li><b>double → float 的窄化发生在写盘那一刻</b>：Node 的 {@code rows} 是 JS number
 *       （双精度），{@code writeFloatLE} 就地舍入成单精度；Java 侧同样接受 {@code double[]}
 *       并用 {@code (float)} 窄化（IEEE 754 round-to-nearest，两侧同规）。
 *       读回来是 {@code float[]}，之后的归一化在 {@code double} 里做（见
 *       {@code VectorQaDataset}，批次 V3a）；</li>
 *   <li><b>缓冲区长度按 {@code texts.length} 算</b>，而维度校验按每行的长度算 ⇒
 *       「{@code rows} 的行数与 {@code texts} 不一致」在 Node 侧表现为越界写异常，
 *       Java 侧同样让它抛（{@link IndexOutOfBoundsException}），<b>不</b>额外加一层友好校验，
 *       免得两侧的错误时机分叉。</li>
 * </ul>
 *
 * <p>错误文案逐字照抄：维度不符是「第 N 行向量维度 X ≠ D」（N 是 <b>0 起</b>的行号），
 * 长度不符是「向量文件长度与索引不一致」。
 */
public final class VectorQaVectors {

    /** 一个 float32 分量的字节数。 */
    public static final int BYTES_PER_COMPONENT = 4;

    private VectorQaVectors() {
    }

    /** 读回后的向量集：{@code data} 长度恒为 {@code dim * texts.size()}，行主序。 */
    public record Vectors(int dim, List<String> texts, float[] data) {

        public int count() {
            return texts == null ? 0 : texts.size();
        }
    }

    /**
     * 编码成 f32 小端字节。
     *
     * @param dim   配置维度（{@code embeddingStatus().dim}）
     * @param texts 去重后的文本，行序即存放序
     * @param rows  与 {@code texts} 等长的向量（双精度，写盘时窄化成单精度）
     */
    public static byte[] encode(int dim, List<String> texts, List<double[]> rows) {
        int count = texts == null ? 0 : texts.size();
        ByteBuffer buffer = ByteBuffer.allocate(count * dim * BYTES_PER_COMPONENT)
                .order(ByteOrder.LITTLE_ENDIAN);
        for (int row = 0; row < (rows == null ? 0 : rows.size()); row++) {
            double[] vector = rows.get(row);
            if (vector == null || vector.length != dim) {
                throw new IllegalArgumentException(
                        "第 " + row + " 行向量维度 " + (vector == null ? 0 : vector.length) + " ≠ " + dim);
            }
            for (int component = 0; component < dim; component++) {
                buffer.putFloat((float) vector[component]);
            }
        }
        return buffer.array();
    }

    /** 索引文件的内容：{@code {dim, count, texts}}，键序固定。 */
    public static ObjectNode index(int dim, List<String> texts) {
        ObjectNode index = Json.obj();
        index.put("dim", dim);
        index.put("count", texts == null ? 0 : texts.size());
        ArrayNode items = Json.arr();
        if (texts != null) {
            texts.forEach(items::add);
        }
        index.set("texts", items);
        return index;
    }

    /**
     * 解码；索引缺失（{@code null}）时返回 {@code null}，与 Node 的
     * {@code if (!index) return null} 一致——调用方据此判「尚未向量化」。
     *
     * @throws IllegalStateException 字节数与 {@code count * dim * 4} 不符（半截文件 / 维度改过）
     */
    public static Vectors decode(byte[] bytes, JsonNode index) {
        if (index == null || index.isNull() || index.isMissingNode()) {
            return null;
        }
        int dim = index.path("dim").asInt();
        int count = index.path("count").asInt();
        byte[] raw = bytes == null ? new byte[0] : bytes;
        if (raw.length != (long) count * dim * BYTES_PER_COMPONENT) {
            throw new IllegalStateException("向量文件长度与索引不一致");
        }
        List<String> texts = new ArrayList<>();
        index.path("texts").forEach(item -> texts.add(item.asText()));
        ByteBuffer buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        float[] data = new float[count * dim];
        for (int slot = 0; slot < data.length; slot++) {
            data[slot] = buffer.getFloat(slot * BYTES_PER_COMPONENT);
        }
        return new Vectors(dim, texts, data);
    }

    /**
     * 一个 JSON 数组 → {@code double[]}（批次 V6 的 worker 读 {@code testsets/<id>.json} 的
     * {@code vectors} 用）。
     *
     * <p>⚠ 元素一律走 {@code asDouble()}：JSON 里的 {@code null} 折成 {@code 0.0}、
     * 字符串数字折成它的值——与 JS 的 {@code +v} 在<b>这两个</b>输入上同结果
     * （{@code +null === 0}、{@code +'0.5' === 0.5}）。真出现 {@code null} 说明测试集的
     * 向量化写坏了，下游的维度守卫会挡住，不在这里提前编一个错误码。
     */
    public static double[] rowOf(JsonNode row) {
        double[] vector = new double[row == null ? 0 : row.size()];
        if (row != null) {
            for (int index = 0; index < vector.length; index++) {
                vector[index] = row.get(index).asDouble();
            }
        }
        return vector;
    }

    /** {@link #rowOf} 的整表版：{@code vectors} 数组 → {@code List<double[]>}（保序）。 */
    public static List<double[]> rowsOf(JsonNode array) {
        List<double[]> rows = new ArrayList<>();
        if (array != null) {
            array.forEach(item -> rows.add(rowOf(item)));
        }
        return rows;
    }
}

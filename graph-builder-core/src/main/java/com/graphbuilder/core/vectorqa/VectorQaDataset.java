package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.vectorqa.VectorQaTexts.Extracted;
import com.graphbuilder.core.vectorqa.VectorQaTexts.IdRecord;
import com.graphbuilder.core.vectorqa.VectorQaTexts.TextItem;
import com.graphbuilder.core.vectorqa.VectorQaVectors.Vectors;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 质检数据集：把「文本抽取结果」与「去重向量」拼成一张<b>归一化</b>的条目表，
 * 对应 Node {@code tools/vector-qa/checks.js} 的 {@code buildDataset(extracted, vectors)}。
 *
 * <p>Node 返回的是一个裸对象 {@code {dim, M, U, items, records, names}}；Java 侧收成
 * 一个不可变类（六个访问器一一对应），因为下游 {@link VectorQaMaths#cosineToRows} 与
 * 批次 V3b 的 {@code runChecks} 都要反复读这几个字段，用裸 record 传六个参数会漏。
 *
 * <p>四条口径逐字照抄（方案 §6 红线 2 / 3 / 7）：
 * <ul>
 *   <li><b>红线 #2：float32 读入 → float64 归一化</b>。{@code data} 来自
 *       {@link VectorQaVectors#decode}，是 {@code float[]}；这里<b>先</b>把分量抬成
 *       {@code double} <b>再</b>做 {@code v * v} 累加。⚠ Java 的 {@code float * float}
 *       还是 {@code float}，直接写 {@code n += data[o + d] * data[o + d]} 会在
 *       次正规数上出可见差异：{@code 1e-45} 是 float32 的最小次正规数，float 累加得
 *       {@code 0} ⇒ 整行被判「范数为 0」抛错，而 Node 那边归一化后是 {@code 1}。</li>
 *   <li><b>红线 #3：判据是 {@code !(n > 0)} 而不是 {@code n == 0}</b>。NaN 的
 *       {@code > 0} 为假 ⇒ 含 NaN 的行与全零行走<b>同一条</b>抛出路径、同一段文案。</li>
 *   <li><b>红线 #7：{@code -0} 的符号位在 {@code U} 里保留</b>。{@code -0 / 正数} 还是
 *       {@code -0}，只有序列化时才写成 {@code 0}（{@code JSON.stringify(-0)} 与
 *       {@link com.graphbuilder.core.text.JsNumbers#toString} 同果）。</li>
 *   <li><b>去重表的重名以「后者覆盖前者」为准</b>：Node 是
 *       {@code new Map(texts.map((t, r) => [t, r]))}，同一文本出现两次时留下<b>大</b>行号。
 *       正常情况下 {@code texts} 由 {@link VectorQaTexts#uniqueTexts} 产出、不会有重名，
 *       但语义要钉住（golden 的 {@code buildDatasetDuplicateVectorTextLastRowWins}）。</li>
 * </ul>
 *
 * <p>三条错误文案同样逐字照抄，且<b>不可合并</b>：
 * {@code 向量数据长度不一致：<len> ≠ <M> × <dim>}（{@code !dim} 先短路，所以
 * {@code dim = 0} 且长度恰好也是 0 时仍然抛，文案是「0 ≠ 0 × 0」）、
 * {@code 向量范数为 0：<text>}（带出问题的文本）、{@code 文本缺少向量：<text>}。
 * ⚠ 与 {@link VectorQaMaths#normalizeVector} 那条<b>不带</b>文本的
 * 「向量范数为 0」是两处独立文案。
 *
 * <p>跨 ID 的相同文本<b>各算一个条目但共用一行向量</b>（{@code rowOf} 是 text → row），
 * 这正是「完全相同文本」判定的数值基础：两个条目指向同一行 ⇒ 余弦恒为 1。
 */
public final class VectorQaDataset {

    private final int dim;
    private final int m;
    private final double[] u;
    private final List<Item> items;
    private final List<IdRecord> records;
    private final Map<String, String> names;

    private VectorQaDataset(int dim, int m, double[] u, List<Item> items, List<IdRecord> records,
                            Map<String, String> names) {
        this.dim = dim;
        this.m = m;
        this.u = u;
        this.items = Collections.unmodifiableList(items);
        this.records = Collections.unmodifiableList(records);
        this.names = Collections.unmodifiableMap(names);
    }

    /**
     * 一个条目：某 ID 下的某条文本，{@code row} 是它在去重表里的行号。
     *
     * <p>⚠ {@link #toJson()} 的<b>键序</b>也是产物的一部分
     * （{@code idx, id, name, text, kind, kinds, fields, row}），前端报告直接吃这个形状。
     */
    public record Item(int idx, String id, String name, String text, String kind,
                       List<String> kinds, List<String> fields, int row) {

        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            out.put("idx", idx);
            out.put("id", id);
            out.put("name", name);
            out.put("text", text);
            out.put("kind", kind);
            ArrayNode kindList = Json.arr();
            kinds.forEach(kindList::add);
            out.set("kinds", kindList);
            ArrayNode fieldList = Json.arr();
            fields.forEach(fieldList::add);
            out.set("fields", fieldList);
            out.put("row", row);
            return out;
        }
    }

    /** 向量维度（0 表示尚未向量化；{@link #build} 遇 0 直接抛）。 */
    public int dim() {
        return dim;
    }

    /** 去重后的文本行数（Node 侧的 {@code M}）。 */
    public int m() {
        return m;
    }

    /** 行主序的单位向量，长度 {@code m * dim}（Node 侧的 {@code U}，Float64Array）。 */
    public double[] u() {
        return u;
    }

    /** 展开后的条目（每个 ID 的每条文本一条）。 */
    public List<Item> items() {
        return items;
    }

    /** 原样的 ID 记录（Node 侧的 {@code records: extracted.ids}）。 */
    public List<IdRecord> records() {
        return records;
    }

    /** ID → 显示名（缺失时是空串）。⚠ 保插入序，与 JS 的 {@code Map} 一致。 */
    public Map<String, String> names() {
        return names;
    }

    /**
     * 建数据集。
     *
     * @param extracted {@link VectorQaTexts#extractTexts} 的结果（只用 {@code ids}）
     * @param vectors   {@link VectorQaVectors#decode} 的结果（{@code dim} / {@code texts} / {@code data}）
     * @throws IllegalStateException 长度不一致、维度为 0、范数不是正数、文本没有向量
     */
    public static VectorQaDataset build(Extracted extracted, Vectors vectors) {
        List<String> texts = vectors.texts();
        int m = texts.size();
        int dim = vectors.dim();
        float[] data = vectors.data();
        if (dim == 0 || data.length != (long) m * dim) {
            throw new IllegalStateException(
                    "向量数据长度不一致：" + data.length + " ≠ " + m + " × " + dim);
        }
        Map<String, Integer> rowOf = new LinkedHashMap<>();
        for (int r = 0; r < m; r++) {
            rowOf.put(texts.get(r), r);
        }
        double[] u = new double[m * dim];
        for (int r = 0; r < m; r++) {
            int offset = r * dim;
            double norm = 0;
            for (int d = 0; d < dim; d++) {
                double value = data[offset + d];
                norm += value * value;
            }
            norm = Math.sqrt(norm);
            if (!(norm > 0)) {
                throw new IllegalStateException("向量范数为 0：" + texts.get(r));
            }
            for (int d = 0; d < dim; d++) {
                u[offset + d] = data[offset + d] / norm;
            }
        }
        List<Item> items = new ArrayList<>();
        for (IdRecord record : extracted.ids()) {
            for (TextItem text : record.texts()) {
                Integer row = rowOf.get(text.text());
                if (row == null) {
                    throw new IllegalStateException("文本缺少向量：" + text.text());
                }
                items.add(new Item(items.size(), record.id(), blankToEmpty(record.name()), text.text(),
                        text.kind(), text.kinds(), text.fields(), row.intValue()));
            }
        }
        Map<String, String> names = new LinkedHashMap<>();
        for (IdRecord record : extracted.ids()) {
            names.put(record.id(), blankToEmpty(record.name()));
        }
        return new VectorQaDataset(dim, m, u, items, extracted.ids(), names);
    }

    /** {@code rec.name || ''}：{@code null} 与空串同果。 */
    private static String blankToEmpty(String name) {
        return name == null || name.isEmpty() ? "" : name;
    }
}

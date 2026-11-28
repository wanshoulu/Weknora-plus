package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.text.JsNumbers;

import java.util.Arrays;

/**
 * 向量质检的<b>数值核</b>，对应 Node {@code tools/vector-qa/checks.js} 的
 * {@code cosineToRows} / {@code cosineOfRows} / {@code normalizeVector} / {@code quantile} /
 * {@code describeSorted} / {@code describeValues} / {@code makeFineHistogram} /
 * {@code histogramIndex} / {@code round4} 与两个常量 {@code EXACT_PAIR_LIMIT} / {@code HIST_BIN}。
 *
 * <p>这一类是整个 vector-qa 里<b>唯一不可谈判</b>的部分：产物是分数、分位数、名次与分级，
 * 差一个 ULP 就会让「误判 / 无法区分」翻面，前端报告直接变样（方案 §6 的红线 2–9）。
 * 因此下面每一条口径都<b>逐字照抄</b>而不做「数学上更对」的改动：
 *
 * <ul>
 *   <li><b>红线 #4：夹取发生在每次内积之后</b>。{@code s > 1 ? 1 : (s < -1 ? -1 : s)}
 *       写在 {@link #cosineToRows} 与 {@link #cosineOfRows} 的<b>循环体内 / 返回前</b>，
 *       不是「算完一批再统一夹」。夹取是<b>单向截断</b>：自点积算出
 *       {@code 0.9999999999999999} 时<b>不会</b>被抬成 1（{@code > 1} 不成立）。</li>
 *   <li><b>红线 #5：分位数是 numpy 默认的线性插值口径</b>，
 *       {@code pos = (n - 1) * q}、{@code lo = floor(pos)}、{@code hi = ceil(pos)}，
 *       返回 {@code sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo)}。
 *       ⚠ {@code pos} 的浮点误差<b>不许抹平</b>：{@code n = 8, q = 0.05} 时
 *       {@code 7 * 0.05} 是 {@code 0.35000000000000003}，插值结果是
 *       {@code 1.3500000000000001} 而不是 {@code 1.35}。</li>
 *   <li><b>红线 #6：排序走 {@code Arrays.sort(double[])}</b>，它的全序与
 *       {@code Float64Array.prototype.sort} 逐条相同——两者都把 {@code -0.0} 排在
 *       {@code +0.0} <b>之前</b>、把 {@code NaN} 排在<b>最后</b>。
 *       ⚠ 不能用 {@code Arrays.sort(Object[])} 或 {@code List.sort} 配 {@code Double.compare}
 *       之外的比较器，也<b>绝不能</b>用 {@code String} 排序（JS 的
 *       {@code Array.prototype.sort} 默认比较器是字典序，会把 {@code [10,9,2,1]} 排成
 *       {@code [1,10,2,9]}——Node 侧正是靠 {@code Float64Array.from(values).sort()} 躲开这个坑）。</li>
 *   <li><b>红线 #7：{@code round4} 必须先走 {@link JsNumbers#round}</b>。
 *       JDK 的 {@code Math.round(double)} 返回 {@code long}，且
 *       {@code Math.round(NaN) == 0}、{@code Math.round(Infinity) == Long.MAX_VALUE}，
 *       而 JS 的 {@code Math.round} 对这两者<b>原样返回</b> ⇒ 直接用 JDK 会让
 *       {@code round4(NaN)} 从 {@code NaN} 变成 {@code 0}。
 *       另两处：{@code round4(-0.0)} 是 {@code -0.0}（不是 {@code 0.0}，序列化时才写成 {@code 0}）；
 *       {@code 0.00015 * 10000} 是 {@code 1.4999999999999998} ⇒ 结果是 {@code 0.0001}
 *       <b>不是</b> {@code 0.0002}（十进制直觉在这里是错的）。</li>
 *   <li><b>红线 #8：两条分位数通道都在这一类里</b>。跨 ID 对数不超过
 *       {@link #EXACT_PAIR_LIMIT} 时走精确排序 + {@link #describeSorted}，
 *       超过时走 {@link #makeFineHistogram()} 的 1e-4 宽度直方图近似。
 *       阈值本身是机械抽取的（golden 的 {@code exactPairLimitSource}），改了就红。</li>
 *   <li><b>红线 #9：{@link #histogramIndex} 对 {@code NaN} 返回 {@code NaN}</b>，
 *       因为 JS 的 {@code Math.min} / {@code Math.max} 遇 NaN 不夹取。
 *       Java 侧同样返回 {@code double} 而不是 {@code int}——收成 {@code int} 会把 NaN
 *       变成 0，把「这一格没有分布」伪装成「落在最低箱」。</li>
 * </ul>
 *
 * <p>⚠ {@code cosineOfRows} / {@code makeFineHistogram} / {@code histogramIndex} 在 Node 侧
 * 是<b>模块私有</b>的（不在 {@code module.exports} 里），这里刻意保持同样的可见性层级：
 * 它们是 {@code public} 的（Java 没有「模块私有」），但只有
 * {@code VectorQaDataset} 与后续的 {@code VectorQaChecks} 会用；对拍靠生成器的
 * 「追加导出副本」手法拍到（{@code docs/03-parity-testing.md} §3.30）。
 *
 * <p>⚠ 与 {@code core/text/SheetJsFormat} 无关：vector-qa 的两条读入通道都不走 SSF
 * （台账 #229），这一类里的数字也<b>不</b>经过任何格式化——出口只有
 * {@link Stats#toJson()}（API 形状，NaN/Infinity → {@code null}）与
 * golden 对拍用的 {@link JsNumbers#toString} 字面量两种。
 */
public final class VectorQaMaths {

    /**
     * 跨 ID 对数的「精确 / 近似」分界（红线 #8）。
     *
     * <p>Node 原文是 {@code const EXACT_PAIR_LIMIT = 30_000_000;}（数字分隔符是 JS 语法糖，
     * 值就是三千万）。golden 的 {@code exactPairLimitSource} 抠的就是这一行 ⇒
     * 宿主要调阈值必须两边一起调，否则对拍立刻红。
     */
    public static final long EXACT_PAIR_LIMIT = 30_000_000L;

    /** 页面分布图的分箱宽度（红线 #9）。Node 原文 {@code const HIST_BIN = 0.02;}。 */
    public static final double HIST_BIN = 0.02d;

    /**
     * 分布图的箱数：{@code Math.round(2 / HIST_BIN)}。
     *
     * <p>⚠ 刻意<b>算出来</b>而不是写死 100：{@code 0.02} 不是精确二进制数，
     * {@code 2 / 0.02} 在 double 里不等于 2 的整数倍时全靠 {@code Math.round} 兜住，
     * 写死常量会把这层依赖藏起来。
     */
    public static final int HIST_BINS = (int) JsNumbers.round(2.0d / HIST_BIN);

    /** 近似直方图的箱数（{@code new Float64Array(20001)}，即 1e-4 宽度覆盖 [-1, 1]）。 */
    public static final int FINE_BINS = 20001;

    /** 近似直方图的分辨率倒数：箱号 = {@code Math.round((v + 1) * FINE_SCALE)}。 */
    public static final int FINE_SCALE = 10000;

    private VectorQaMaths() {
    }

    /**
     * 分布统计量：{@code {count, min, p5, p10, median, p95, max, mean}}，
     * 近似通道再多一个 {@code approximate: true}。
     *
     * <p>⚠ <b>键序与键的存在性都是产物的一部分</b>：空集时 {@code count} 是数字 {@code 0}
     * 而其余七项是 {@code null}；{@link #describeSorted} 的结果<b>没有</b> {@code approximate}
     * 键（Node 的 {@code makeFineHistogram().describe()} 在 {@code count === 0} 时直接
     * {@code return describeSorted([])}，于是那一支也没有）。
     *
     * @param count       样本数（空集是 0，不是 null）
     * @param approximate {@code null} = 精确通道（键不出现）；{@code TRUE} = 近似通道
     */
    public record Stats(int count, Double min, Double p5, Double p10, Double median, Double p95,
                        Double max, Double mean, Boolean approximate) {

        /** 空集的产物：{@code count: 0} + 七个 {@code null}，且没有 {@code approximate} 键。 */
        public static Stats empty() {
            return new Stats(0, null, null, null, null, null, null, null, null);
        }

        /**
         * API 形状的序列化：数值走 {@link Json#jsNumber}（JS 字面量写法，
         * {@code NaN} / {@code Infinity} 折成 {@code null}、{@code -0.0} 写成 {@code 0}），
         * 与 {@code JSON.stringify} 逐字相同。
         */
        public ObjectNode toJson() {
            ObjectNode out = Json.obj();
            Json.putNumber(out, "count", count);
            putNumber(out, "min", min);
            putNumber(out, "p5", p5);
            putNumber(out, "p10", p10);
            putNumber(out, "median", median);
            putNumber(out, "p95", p95);
            putNumber(out, "max", max);
            putNumber(out, "mean", mean);
            if (approximate != null) {
                out.put("approximate", approximate.booleanValue());
            }
            return out;
        }

        private static void putNumber(ObjectNode target, String field, Double value) {
            target.set(field, value == null ? com.fasterxml.jackson.databind.node.NullNode.getInstance()
                    : Json.jsNumber(value.doubleValue()));
        }
    }

    // ── 余弦（红线 #4）──

    /**
     * 查询向量与全部去重向量的余弦，写进调用方给的 {@code out}（长度须为 {@code ds.m()}）。
     *
     * <p>对应 {@code cosineToRows(ds, q, qOff, out)}：{@code q} 可以是 {@code ds.u()}
     * 本身（此时 {@code qOff = row * dim} 选中某一行），也可以是<b>外部</b>向量——
     * 后者<b>不会被归一化</b>，函数原样拿它做点积，于是结果可能远超 1 并被夹取。
     *
     * @return 就是 {@code out} 本身（Node 返回同一个引用，调用方靠这个链式写法）
     */
    public static double[] cosineToRows(VectorQaDataset dataset, double[] query, int queryOffset, double[] out) {
        double[] unit = dataset.u();
        int dim = dataset.dim();
        int rows = dataset.m();
        for (int x = 0; x < rows; x++) {
            int offset = x * dim;
            double sum = 0;
            for (int d = 0; d < dim; d++) {
                sum += query[queryOffset + d] * unit[offset + d];
            }
            out[x] = clamp(sum);
        }
        return out;
    }

    /** 第 {@code r1} 行与第 {@code r2} 行去重向量的余弦（{@code r} 是<b>行号</b>不是条目号）。 */
    public static double cosineOfRows(VectorQaDataset dataset, int r1, int r2) {
        double[] unit = dataset.u();
        int dim = dataset.dim();
        int a = r1 * dim;
        int b = r2 * dim;
        double sum = 0;
        for (int d = 0; d < dim; d++) {
            sum += unit[a + d] * unit[b + d];
        }
        return clamp(sum);
    }

    /** {@code s > 1 ? 1 : (s < -1 ? -1 : s)}。⚠ NaN 两个比较都为假 ⇒ 原样返回 NaN。 */
    private static double clamp(double sum) {
        return sum > 1 ? 1 : (sum < -1 ? -1 : sum);
    }

    /**
     * 归一化成单位向量（红线 #2 的「外部查询向量」那一支）。
     *
     * <p>累加、开方、除法全在 {@code double} 里做；判据是 {@code !(n > 0)} 而不是
     * {@code n == 0}，于是 {@code NaN} 走<b>同一条</b>抛出路径（红线 #3）。
     * ⚠ 文案<b>不带</b>出问题的文本——与 {@link VectorQaDataset#build} 里那条
     * 「向量范数为 0：&lt;text&gt;」不同，两者不能合并。
     *
     * @throws IllegalStateException 范数不是正数（全零、含 NaN、含 Infinity 导致的 NaN）
     */
    public static double[] normalizeVector(double[] vector) {
        double norm = 0;
        for (int d = 0; d < vector.length; d++) {
            norm += vector[d] * vector[d];
        }
        norm = Math.sqrt(norm);
        if (!(norm > 0)) {
            throw new IllegalStateException("向量范数为 0");
        }
        double[] out = new double[vector.length];
        for (int d = 0; d < vector.length; d++) {
            out[d] = vector[d] / norm;
        }
        return out;
    }

    // ── 分位数与分布（红线 #5 / #6）──

    /**
     * 线性插值分位数（numpy 默认口径，红线 #5）。
     *
     * @param sorted <b>已升序</b>的样本。⚠ 函数<b>不排序</b>：名字里的 sorted 是前置条件不是承诺，
     *               喂未排序数组就照位置取值（{@code median} 会是 {@code values[n/2]} 而不是真中位数）
     * @param q      分位点，取值范围 [0, 1]
     * @return 空集时是 {@code null}（不是 NaN、不是 0）
     */
    public static Double quantile(double[] sorted, double q) {
        int n = sorted.length;
        if (n == 0) {
            return null;
        }
        double pos = (n - 1) * q;
        int lo = (int) Math.floor(pos);
        int hi = (int) Math.ceil(pos);
        return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo);
    }

    /**
     * 已排序样本的分布统计量。
     *
     * <p>{@code min} 是 {@code sorted[0]}、{@code max} 是 {@code sorted[n - 1]}，
     * {@code mean} 是<b>从左到右</b>累加后除以 n（换累加序会在末位分叉，
     * 例如 {@code [0.1, 0.2, 0.3]} 的均值是 {@code 0.20000000000000004} 而不是 {@code 0.2}）。
     */
    public static Stats describeSorted(double[] sorted) {
        int n = sorted.length;
        if (n == 0) {
            return Stats.empty();
        }
        double sum = 0;
        for (int i = 0; i < n; i++) {
            sum += sorted[i];
        }
        return new Stats(n, sorted[0], quantile(sorted, 0.05d), quantile(sorted, 0.10d),
                quantile(sorted, 0.5d), quantile(sorted, 0.95d), sorted[n - 1], sum / n, null);
    }

    /**
     * 任意顺序样本的分布统计量：先 {@code Float64Array.from(values).sort()} 再
     * {@link #describeSorted}。
     *
     * <p>{@link Arrays#sort(double[])} 的全序与 TypedArray 的 {@code SortCompare} 逐条相同
     * （{@code -0.0 < +0.0}、{@code NaN} 最大），所以这里<b>不需要</b>任何额外处理（红线 #6）。
     */
    public static Stats describeValues(double[] values) {
        return describeSorted(sortValues(values));
    }

    /**
     * {@code Float64Array.from(values).sort()}：复制一份再按 TypedArray 的全序升序排。
     *
     * <p>单独抽出来是因为 {@link #quantile} 要求入参<b>已排序</b>却不排序，
     * 而 {@code buildPairs} 需要先排好再取分位（{@code correctMargins}），
     * {@code runChecks} 也需要它排 {@code interVals}。口径与 {@link #describeValues} 里
     * 那句完全一致（红线 #6），所以两处共用一个实现，免得将来只改一边。
     *
     * @param values 任意顺序的样本，<b>不会被就地修改</b>
     * @return 新的已排序数组
     */
    public static double[] sortValues(double[] values) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        return sorted;
    }

    // ── 1e-4 宽度直方图（红线 #8 的近似分支）──

    /**
     * 建一个空的近似直方图。对应 Node 的 {@code makeFineHistogram()}（模块私有）。
     *
     * <p>⚠ 三条 JS 特有的行为必须照抄：
     * <ul>
     *   <li><b>越界箱号被静默丢弃</b>：{@code bins} 只有 {@value #FINE_BINS} 格，
     *       {@code v > 1} 或 {@code v < -1} 时箱号越界，TypedArray 的写入<b>不报错也不生效</b>，
     *       而 {@code count} / {@code sum} / {@code min} / {@code max} <b>照常累加</b>
     *       ⇒ 极端情况下所有分位数都会走到「扫完全部箱都不满足」的 {@code return max} 兜底；</li>
     *   <li>{@code Math.round} 是 {@code floor(x + 0.5)}（半数<b>向 +∞</b>），
     *       不是银行家舍入 ⇒ 用 {@link JsNumbers#round}；</li>
     *   <li>{@code count === 0} 时 {@code describe()} 直接返回 {@link #describeSorted} 的空集产物，
     *       于是<b>没有 {@code approximate} 键</b>。</li>
     * </ul>
     */
    public static FineHistogram makeFineHistogram() {
        return new FineHistogram();
    }

    /**
     * {@link #makeFineHistogram} 的产物。<b>刻意不是 record</b>：它有累加状态，
     * 与 Node 那个闭包对象一一对应（{@code add} / {@code describe} 两个方法）。
     */
    public static final class FineHistogram {

        private final double[] bins = new double[FINE_BINS];
        private int count;
        private double sum;
        private double min = Double.POSITIVE_INFINITY;
        private double max = Double.NEGATIVE_INFINITY;

        private FineHistogram() {
        }

        /** 加一个样本。箱号越界（含 {@code NaN}）时只丢<b>箱</b>，其余统计量照常累加。 */
        public void add(double value) {
            double index = JsNumbers.round((value + 1) * FINE_SCALE);
            if (!Double.isNaN(index) && index >= 0 && index < FINE_BINS) {
                bins[(int) index] += 1;
            }
            count++;
            sum += value;
            if (value < min) {
                min = value;
            }
            if (value > max) {
                max = value;
            }
        }

        /** 已加入的样本数（{@code 0} 时 {@link #describe} 走空集那一支）。 */
        public int count() {
            return count;
        }

        /** 近似分布统计量，{@code approximate} 恒为 {@code TRUE}（空集那一支除外，见类注释）。 */
        public Stats describe() {
            if (count == 0) {
                return describeSorted(new double[0]);
            }
            return new Stats(count, min, at(0.05d), at(0.10d), at(0.5d), at(0.95d), max,
                    sum / count, Boolean.TRUE);
        }

        /**
         * 从累计计数反查分位点：找到第一个让 {@code acc > target} 的箱，返回
         * {@code b / 10000 - 1}（<b>不是</b>原值，所以单值 {@code 0.2} 的分位数是
         * {@code 0.19999999999999996}）。全都找不到时回落 {@code max}。
         */
        private double at(double q) {
            double target = (count - 1) * q;
            double acc = 0;
            for (int b = 0; b < bins.length; b++) {
                acc += bins[b];
                if (acc > target) {
                    return b / (double) FINE_SCALE - 1;
                }
            }
            return max;
        }
    }

    /**
     * 分布图的箱号（红线 #9）：{@code min(max(floor((v + 1) / HIST_BIN), 0), HIST_BINS - 1)}。
     *
     * <p>⚠ 返回 {@code double} 不是 {@code int}：{@code v} 是 {@code NaN} 时 JS 的
     * {@code Math.min} / {@code Math.max} 都不夹取 ⇒ 结果是 {@code NaN}，
     * 而 {@code ±Infinity} 会被夹到 {@code 99} / {@code 0}。
     *
     * <p>⚠ {@code HIST_BIN = 0.02} 不是精确二进制数，所以边界值会「多走一格」：
     * {@code v = -0.98} 时 {@code (v + 1) / 0.02} 是 {@code 1.0000000000000009}、
     * {@code floor} 得 <b>1</b> 而不是 0。这不是 bug，是必须复刻的事实。
     */
    public static double histogramIndex(double value) {
        double bin = Math.floor((value + 1) / HIST_BIN);
        return Math.min(Math.max(bin, 0), HIST_BINS - 1L);
    }

    // ── 四位小数（红线 #7）──

    /**
     * {@code Math.round(v * 10000) / 10000}，{@code null} 原样返回 {@code null}。
     *
     * <p>⚠ 必须先走 {@link JsNumbers#round}（见类注释红线 #7）。另：
     * {@code round4(-0.0)} 是 {@code -0.0}，序列化时才写成 {@code 0}；
     * Node 的 {@code undefined} 与 {@code null} 同果，Java 侧只有一个 {@code null}。
     */
    public static Double round4(Double value) {
        if (value == null) {
            return null;
        }
        return JsNumbers.round(value.doubleValue() * FINE_SCALE) / FINE_SCALE;
    }
}

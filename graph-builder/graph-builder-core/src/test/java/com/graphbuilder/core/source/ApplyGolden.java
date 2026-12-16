package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.projection.GraphProjector;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 2B-2 的对拍夹具：装载 {@code parity/dump-apply.js} 在 Node 版实现上实跑产出的 golden，
 * 并提供与之<b>逐一对应</b>的输入夹具（四张源表 + 真实生产模板）。
 *
 * <p>做成 public 是因为这一段 golden 横跨四个模块：{@code source}（toRows / fromGraphDocument）、
 * {@code projection}（id-tree-mapper / graph-projector）、{@code review}（review-apply），
 * 四组测试必须喂**同一份**输入，否则「行化 → 建树 → 投影 → 应用」这条链路上的偏差会被各自的
 * 夹具差异掩盖掉。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.7。
 */
public final class ApplyGolden {

    public static final String FIXED_NOW = "2026-11-07T08:09:10.123Z";

    private static final String RESOURCE = "/parity/apply-golden.json";

    /** JS {@code new Date().toISOString()} 的固定形状（恒 3 位毫秒）。 */
    private static final Pattern ISO_TIMESTAMP =
            Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");

    /** {@code applyReview} 的 applyId：{@code 'ap-' + Date.now().toString(36) + '-' + 随机 6 位}。 */
    private static final Pattern APPLY_ID = Pattern.compile("\"ap-[0-9a-z]+-[0-9a-z]{1,6}\"");

    /** {@code qualityScan.scan} 的 scanId：{@code 'qs-' + Date.now().toString(36) + '-' + 随机 6 位}。 */
    private static final Pattern SCAN_ID = Pattern.compile("\"qs-[0-9a-z]+-[0-9a-z]{1,6}\"");

    private static JsonNode golden;

    private final ObjectNode template;

    public ApplyGolden() {
        template = loadFixture();
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = ApplyGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-apply.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    public static JsonNode root() {
        return loadGolden();
    }

    /**
     * 比对前归一：ISO 时间戳、applyId / scanId 的随机尾串。
     *
     * <p>Node 侧被 {@code FIXED_NOW} 与 {@code Math.random() => 0.5} 钉死，Java 侧走真实时钟
     * （{@link com.graphbuilder.core.json.Timestamps#now()}）与真实随机数，这三类值注定不同。
     * 归一必须**两侧同做**，否则会退化成「比时间戳」而不是「比语义」。
     *
     * <p>代价是「显式传入的时间戳」（如 {@code generatedAt: '2020-01-02T03:04:05.000Z'}）也会被
     * 一起吃掉——那条分支由 {@code GraphProjectorProjectTest#generatedAtOption} 单独断言原值。
     */
    public static String normalize(String json) {
        String text = ISO_TIMESTAMP.matcher(json).replaceAll("\"<ts>\"");
        text = APPLY_ID.matcher(text).replaceAll("\"ap-<id>\"");
        return SCAN_ID.matcher(text).replaceAll("\"qs-<id>\"");
    }

    /** 取一段 golden 的紧凑原文（golden 里存的就是 {@code JSON.stringify} 的结果）。 */
    public static String segment(String group, String name) {
        JsonNode node = loadGolden().path(group).path(name);
        assertThat(node.isTextual()).as("golden.%s.%s 应是字符串", group, name).isTrue();
        return node.asText();
    }

    public ObjectNode template() {
        return template.deepCopy();
    }

    private static ObjectNode loadFixture() {
        try (InputStream stream = ApplyGolden.class.getResourceAsStream("/fixtures/template.intent.v4.json")) {
            assertThat(stream).as("fixtures/template.intent.v4.json 应存在于 test resources").isNotNull();
            return (ObjectNode) Json.mapper().readTree(stream);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    // ── 源表夹具（与 dump-apply.js 的 modelRow / buildModel / 四张表同构）──

    /** 一行源表：字段与键序照抄 dump-apply.js 的 {@code modelRow}，未覆盖的字段取空值。 */
    public static ObjectNode row(int rowNumber, String funcId, String parentId, String name) {
        ObjectNode row = Json.obj();
        row.put("rowNumber", rowNumber);
        row.put("funcId", funcId);
        row.put("parentId", parentId);
        row.put("name", name);
        row.put("path", "");
        row.put("description", "");
        row.set("keywords", Json.arr());
        row.set("termSets", Json.arr());
        row.set("aliases", Json.arr());
        row.set("negatives", Json.arr());
        row.set("capabilityRefs", Json.arr());
        row.set("sameIds", Json.arr());
        row.set("samePaths", Json.arr());
        row.set("confusedIds", Json.arr());
        row.set("confusedPaths", Json.arr());
        row.set("confusedNotes", Json.arr());
        row.put("jumpParam", "");
        row.putNull("intentFlag");
        row.put("level", "");
        row.put("rowStatus", "valid");
        return row;
    }

    public static ObjectNode model(ArrayNode rows) {
        ObjectNode model = Json.obj();
        model.put("schema", 1);
        ArrayNode headers = Json.arr();
        headers.add("功能ID");
        headers.add("功能名称");
        headers.add("上级功能ID");
        model.set("headers", headers);
        model.set("rows", rows);
        return model;
    }

    /** 列表字段一次性铺进去（{@code null} 表示保持空数组）。 */
    public static ObjectNode list(ObjectNode row, String field, String... values) {
        ArrayNode array = Json.arr();
        for (String value : values) {
            array.add(value);
        }
        row.set(field, array);
        return row;
    }

    /** R04 exact（别名跨功能完全相同）+ R02 exact（负例与别名相同）+ R01（描述与别名冲突）。 */
    public static ObjectNode conflictModel() {
        ArrayNode rows = Json.arr();
        ObjectNode root = row(1, "00000", "", "手机银行");
        root.put("path", "手机银行");
        rows.add(root);
        ObjectNode domain = row(2, "10000", "00000", "账户");
        domain.put("path", "手机银行>账户");
        rows.add(domain);
        ObjectNode balance = row(3, "10001", "10000", "余额查询");
        balance.put("path", "手机银行>账户>余额查询");
        balance.put("description", "查询账户余额");
        list(balance, "aliases", "查余额", "怎么转账");
        list(balance, "keywords", "余额");
        list(balance, "termSets", "余额查询");
        list(balance, "negatives", "怎么转账");
        balance.put("intentFlag", true);
        list(balance, "capabilityRefs", "CAP001");
        balance.put("jumpParam", "accountId=1");
        rows.add(balance);
        ObjectNode detail = row(4, "10002", "10000", "明细查询");
        detail.put("path", "手机银行>账户>明细查询");
        detail.put("description", "查询交易明细");
        list(detail, "aliases", "查余额");
        detail.put("intentFlag", true);
        rows.add(detail);
        ObjectNode transfer = row(5, "10003", "10000", "转账汇款");
        transfer.put("path", "手机银行>账户>转账汇款");
        transfer.put("description", "办理转账");
        list(transfer, "aliases", "转账");
        list(transfer, "negatives", "转账", "不要转账");
        transfer.put("intentFlag", true);
        rows.add(transfer);
        return model(rows);
    }

    /** 语义关系表：ID 引用 + 路径兜底 + 说明对齐 + 同名兄弟歧义 + 自环 + 悬空引用。 */
    public static ObjectNode relationModel() {
        ArrayNode rows = Json.arr();
        rows.add(path(row(1, "R0", "", "手机银行"), "手机银行"));
        rows.add(path(row(2, "R1", "R0", "账户"), "手机银行>账户"));
        ObjectNode r2 = path(row(3, "R2", "R1", "余额查询"), "手机银行>账户>余额查询");
        list(r2, "sameIds", "R3");
        list(r2, "confusedIds", "R4", "R5");
        list(r2, "confusedNotes", "余额与可用余额口径不同", "只此一条说明");
        rows.add(r2);
        ObjectNode r3 = path(row(4, "R3", "R1", "可用余额查询"), "手机银行>账户>可用余额查询");
        list(r3, "sameIds", "R2");
        rows.add(r3);
        rows.add(path(row(5, "R4", "R1", "明细查询"), "手机银行>账户>明细查询"));
        // 同名兄弟：路径兜底解析「手机银行>账户>重复名」会命中两条 → ambiguous
        rows.add(path(row(6, "R5", "R1", "重复名"), "手机银行>账户>重复名"));
        rows.add(path(row(7, "R6", "R1", "重复名"), "手机银行>账户>重复名"));
        ObjectNode r7 = row(8, "R7", "R1", "路径引用行");
        list(r7, "samePaths", "手机银行>账户>明细查询");
        list(r7, "confusedPaths", "手机银行>账户>重复名");
        list(r7, "confusedIds", "R7");
        rows.add(r7);
        ObjectNode r8 = row(9, "R8", "R1", "悬空引用行");
        list(r8, "sameIds", "NOPE");
        list(r8, "confusedIds", "NOPE2");
        rows.add(r8);
        // 说明多于引用：两条说明配一个可解析引用 → noteUnmatched += 1
        ObjectNode r9 = row(10, "R9", "R1", "说明溢出行");
        list(r9, "confusedIds", "R4");
        list(r9, "confusedNotes", "第一条", "第二条");
        rows.add(r9);
        return model(rows);
    }

    /** 能力与场景表：业务功能ID / 跳转参数 / 显式意图标记 / 场景类型五类关键词。 */
    public static ObjectNode capabilityModel() {
        ArrayNode rows = Json.arr();
        ObjectNode c0 = row(1, "C0", "", "手机银行");
        c0.put("path", "手机银行");
        c0.put("intentFlag", false);
        rows.add(c0);
        ObjectNode c1 = row(2, "C1", "C0", "转账查询");
        list(c1, "capabilityRefs", "CAP_Q", "无");
        c1.put("jumpParam", "暂无");
        c1.put("intentFlag", true);
        rows.add(c1);
        ObjectNode c2 = row(3, "C2", "C0", "解约信用卡");
        list(c2, "capabilityRefs", "CAP_C");
        c2.put("jumpParam", "cardId=9");
        rows.add(c2);
        ObjectNode c3 = row(4, "C3", "C0", "修改手机号");
        list(c3, "capabilityRefs", "CAP_M");
        rows.add(c3);
        rows.add(row(5, "C4", "C0", "办理定期存款"));
        rows.add(row(6, "C5", "C0", "年费说明"));
        ObjectNode c6 = row(7, "C6", "C0", "导航目录");
        c6.put("intentFlag", false);
        list(c6, "keywords", "导航");
        rows.add(c6);
        return model(rows);
    }

    /** 脏数据表：重复 ID / 非法 ID / 孤儿父级 / 多根 / 不可渲染行。 */
    public static ObjectNode dirtyModel() {
        ArrayNode rows = Json.arr();
        rows.add(row(1, "D0", "", "根一"));
        rows.add(row(2, "D1", "", "根二"));
        rows.add(row(3, "D0", "D1", "重复根一"));
        rows.add(row(4, "这是一段超过三十二个字符的非法功能ID用来触发格式校验分支", "", "非法ID行"));
        rows.add(row(5, "", "", ""));
        rows.add(row(6, "D2", "MISSING", "孤儿"));
        ObjectNode deprecated = row(7, "D3", "D0", "停用行");
        deprecated.put("rowStatus", "deprecated");
        rows.add(deprecated);
        ObjectNode synthesized = row(8, "D4", "D0", "合成行");
        synthesized.put("rowStatus", "synthesized");
        rows.add(synthesized);
        return model(rows);
    }

    private static ObjectNode path(ObjectNode row, String path) {
        row.put("path", path);
        return row;
    }

    // ── 规范化后的四张表 + 基线投影（A/B/C/D 四组测试共用同一份，链路才自证）──

    public ObjectNode conflict() {
        return SourceModel.normalize(conflictModel());
    }

    public ObjectNode relations() {
        return SourceModel.normalize(relationModel());
    }

    public ObjectNode capabilities() {
        return SourceModel.normalize(capabilityModel());
    }

    public ObjectNode dirty() {
        return SourceModel.normalize(dirtyModel());
    }

    /** {@code sourceModel.toRows(model)}：投影器与 ID 树映射器共用的行化入口。 */
    public ObjectNode prepared(ObjectNode model) {
        return SourceModel.toRows(model);
    }

    /** dump 脚本里的 {@code projectedConflict}：反推（fromGraphDocument）的输入。 */
    public ObjectNode projectedConflict() {
        ObjectNode options = Json.obj();
        options.set("template", template());
        options.put("fileName", "conflict.xlsx");
        return GraphProjector.project(conflict(), options);
    }

    /** {@code graphProjector.project(model, {template})}。 */
    public ObjectNode project(ObjectNode model) {
        ObjectNode options = Json.obj();
        options.set("template", template());
        return GraphProjector.project(model, options);
    }

    /** {@code graphProjector.project(model, {template, fileName})}。 */
    public ObjectNode project(ObjectNode model, String fileName) {
        ObjectNode options = Json.obj();
        options.set("template", template());
        options.put("fileName", fileName);
        return GraphProjector.project(model, options);
    }

    /** {@code Object.assign({}, DEFAULT_COLUMNS, overrides)}：默认列名映射 + 局部覆盖。 */
    public static ObjectNode columns(String... keyValues) {
        ObjectNode columns = Json.obj();
        SourceModel.defaultColumns().forEach(columns::put);
        for (int index = 0; index + 1 < keyValues.length; index += 2) {
            columns.put(keyValues[index], keyValues[index + 1]);
        }
        return columns;
    }
}

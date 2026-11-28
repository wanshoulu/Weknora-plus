package com.graphbuilder.core.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 2D 的对拍夹具：装载 {@code parity/dump-docparse.js} 在 Node 版实现上实跑产出的 golden，
 * 并提供与之逐一对应的源表输入。
 *
 * <p>做成 public 是因为这一段 golden 横跨四个包：{@code text}（CsvParser）、{@code projection}
 * （parseTabularSections）、{@code source}（SourceExcel）、{@code triage}（DocumentTriage），
 * 四组测试必须喂<b>同一份</b>输入夹具，否则「CSV 解析 → 区段切分 → 导出规划」这条链路上的
 * 偏差会被各自的夹具差异掩盖掉。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.8。
 */
public final class DocParseGolden {

    public static final String FIXED_NOW = "2026-11-07T08:09:10.123Z";

    private static final String RESOURCE = "/parity/docparse-golden.json";

    private static JsonNode golden;

    private DocParseGolden() {
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = DocParseGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-docparse.js 生成并提交到 test resources", RESOURCE)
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

    /** 取一段 golden 的紧凑原文（golden 里存的就是 {@code JSON.stringify} 的结果）。 */
    public static String segment(String group, String name) {
        JsonNode node = loadGolden().path(group).path(name);
        assertThat(node.isTextual()).as("golden.%s.%s 应是字符串", group, name).isTrue();
        return node.asText();
    }

    // ── 源表夹具（与 dump-docparse.js 的 modelRow / buildModel / conflictModel 同构）──

    /** 一行源表：字段与键序照抄 dump 脚本的 {@code modelRow({})} 默认值。 */
    public static ObjectNode row(int rowNumber, String funcId, String parentId, String name) {
        ObjectNode row = Json.obj();
        row.put("rowNumber", rowNumber);
        row.put("funcId", funcId);
        row.put("parentId", parentId);
        row.put("name", name);
        row.put("path", "");
        row.put("description", "");
        for (String key : new String[]{"keywords", "termSets", "aliases", "negatives", "capabilityRefs",
                "sameIds", "samePaths", "confusedIds", "confusedPaths", "confusedNotes"}) {
            row.set(key, Json.arr());
        }
        row.put("jumpParam", "");
        row.putNull("intentFlag");
        row.put("level", "");
        row.put("rowStatus", "valid");
        return row;
    }

    /** {@code buildModel(rows)}：三列表头的基线骨架。 */
    public static ObjectNode model(ArrayNode rows) {
        return model(rows, "功能ID", "功能名称", "上级功能ID");
    }

    public static ObjectNode model(ArrayNode rows, String... headers) {
        ObjectNode model = Json.obj();
        model.put("schema", 1);
        ArrayNode headerList = Json.arr();
        for (String header : headers) {
            headerList.add(header);
        }
        model.set("headers", headerList);
        model.set("rows", rows);
        return model;
    }

    public static void list(ObjectNode row, String key, String... values) {
        ArrayNode array = Json.arr();
        for (String value : values) {
            array.add(value);
        }
        row.set(key, array);
    }

    /** dump 脚本的 {@code conflictModel()}：五行基线（根 / 目录 / 三条叶子），带派生字段。 */
    public static ObjectNode conflictModel() {
        ArrayNode rows = Json.arr();
        ObjectNode root = row(1, "00000", "", "手机银行");
        root.put("path", "手机银行");
        rows.add(root);
        ObjectNode account = row(2, "10000", "00000", "账户");
        account.put("path", "手机银行>账户");
        rows.add(account);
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
        list(detail, "confusedIds", "10001");
        list(detail, "confusedNotes", "余额与明细口径不同");
        rows.add(detail);
        ObjectNode transfer = row(5, "10003", "10000", "转账汇款");
        transfer.put("path", "手机银行>账户>转账汇款");
        transfer.put("description", "办理转账");
        list(transfer, "aliases", "转账");
        list(transfer, "negatives", "转账", "不要转账");
        transfer.put("intentFlag", false);
        transfer.put("level", "3");
        rows.add(transfer);
        return model(rows);
    }

    /** 生产模板夹具（与 {@code ApplyGolden} 同一份）。 */
    public static ObjectNode template() {
        try (InputStream stream = DocParseGolden.class.getResourceAsStream("/fixtures/template.intent.v4.json")) {
            assertThat(stream).as("fixtures/template.intent.v4.json 应存在于 test resources").isNotNull();
            return (ObjectNode) Json.mapper().readTree(stream);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }
}

package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;

import java.util.ArrayList;
import java.util.List;

/**
 * 质检明细的 JSONL 读写，对应 Node {@code tools/vector-qa/store.js} 的
 * {@code writeJsonl} / {@code readJsonl}。
 *
 * <p>格式是<b>每行一个紧凑 JSON 对象、行尾 {@code \n}、文件末尾也有一个 {@code \n}</b>；
 * 空数组写成<b>零字节文件</b>（Node 是 {@code '' + ''}，那个三元式的假分支不加换行）。
 *
 * <p>读取端 {@code text.split('\n').filter(Boolean)} 会丢掉所有空串 ⇒ 末尾换行、
 * 以及文件中间意外出现的空行都不会变成解析错误。Java 侧同样跳过空行，
 * 但<b>不</b>跳过「只有空白」的行——JS 的 {@code Boolean('  ') === true}，
 * 那种行会进 {@code JSON.parse} 并抛错（{@code JSON.parse} 允许首尾空白）。
 *
 * <p>解析一律走 {@link Json#parseStrict}（{@code JSON.parse} 的等价物）：
 * 明细文件是自家写的，但半截文件（进程被 SIGKILL 时）必须<b>报错</b>而不是静默读成半个文档。
 */
public final class VectorQaJsonl {

    private VectorQaJsonl() {
    }

    /** {@code rows.map(r => JSON.stringify(r)).join('\n') + (rows.length ? '\n' : '')}。 */
    public static String render(List<? extends JsonNode> rows) {
        if (rows == null || rows.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(rows.size() * 128);
        for (int index = 0; index < rows.size(); index++) {
            if (index > 0) {
                out.append('\n');
            }
            out.append(Json.write(rows.get(index)));
        }
        return out.append('\n').toString();
    }

    /** {@code text.split('\n').filter(Boolean).map(l => JSON.parse(l))}。 */
    public static List<JsonNode> parse(String text) {
        List<JsonNode> rows = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return rows;
        }
        for (String line : text.split("\n", -1)) {
            if (line.isEmpty()) {
                continue;
            }
            rows.add(Json.parseStrict(line));
        }
        return rows;
    }
}

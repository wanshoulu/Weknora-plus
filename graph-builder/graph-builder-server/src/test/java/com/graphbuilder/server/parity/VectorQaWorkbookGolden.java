package com.graphbuilder.server.parity;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 批次 V2b 的对拍夹具：装载 {@code parity/dump-vectorqa.js --server-out} 在 Node 版
 * {@code tools/vector-qa/workbook.js} 的 {@code readWorkbook} 上实跑产出的 <b>B 段</b> golden。
 *
 * <p>⚠ 这份 golden 与 core 的 {@code vectorqa-golden.json} 是<b>两份互不包含</b>的产物：
 * <ul>
 *   <li>core 那份是 A/C/D 三段（311 例，md5 {@code 4e2208fd…}），V2b <b>一个字节都没动</b>；</li>
 *   <li>本份只有 B 段（{@code xlsx} 40 例）。POI 是 server 模块的可选依赖，core 侧没有能跑它的
 *       测试，把 B 段塞进 core golden 只会造出「有用例没人认领」的悬空计数
 *       （{@code VectorQaGolden.assertTotal} 会立刻红）。</li>
 * </ul>
 * 所以这里<b>不复用</b> core 的 {@code VectorQaGolden}，而是照它的形状另写一份小的
 * （{@code record} / {@code args} / {@code expected} / {@code throwSpec} / {@code markCovered}
 * / {@code assertCovered} 六件套同名同义），差异只在「没有 section 这一层」——B 段只有一段。
 *
 * <p><b>全声明式</b>：每条用例把<b>入参</b>一起记在 {@code args} 里（{@code JSON.stringify}
 * 后的紧凑串），Java 侧把 {@code args} 解析出来喂给被测方法 ⇒ 生成器改了用例，
 * Java 侧不可能「照旧绿」。入参有四种写法，由 {@link #bytes(String)} 还原：
 * <table border="1">
 *   <caption>args → 字节</caption>
 *   <tr><th>键</th><th>含义</th></tr>
 *   <tr><td>{@code fixture}</td><td>{@code /fixtures/<名>}：与 Node 侧读的是同一份提交进仓库的字节
 *       （{@code sample-*} 是 2D-2 建的，{@code vq-*} 是 V2b 追加的 18 个）</td></tr>
 *   <tr><td>{@code bytes}</td><td>0–255 的数组，Java 侧逐个还原（短文本字节，B3 组用）</td></tr>
 *   <tr><td>{@code nonString}</td><td>钉 {@code null} 那一支的强转（Node: TypeError）</td></tr>
 *   <tr><td>{@code note}</td><td>纯文档，不参与还原</td></tr>
 * </table>
 *
 * <p><b>异常比对口径</b>：B 段六个 throws 用例的 message <b>全是底层库自己的措辞</b>
 * （{@code Unsupported ZIP file} / {@code Could not find workbook} /
 * {@code Bad compressed size: 0 != 54667068} / {@code Unsupported ZIP Compression method NaN}），
 * Java 侧对应的是 POI 与 jszip 两套完全不同的库 ⇒ 只比「抛了没有」（{@link #assertThrowsAny}），
 * 与 2D-2 那三个 corrupt 夹具同口径。
 *
 * <p><b>已测量的分叉</b>（{@link #assertDivergent}）：B3 组八例 Node <b>成功返回</b>
 * （SheetJS 回落到 DSV / HTML / XLML / UTF-16，而且带类型猜测），Java 侧一律抛
 * {@code VectorQaTextFormatException}。golden 照实记 Node 的产物，测试<b>同时</b>断言两边
 * （台账 #230，与 #226 / #69 同法）：这样「Node 侧行为变了」与「Java 侧口径改了」都能被发现。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.29。
 */
public final class VectorQaWorkbookGolden {

    private static final String RESOURCE = "/parity/vectorqa-workbook-golden.json";

    /** 二进制夹具目录（{@code parity/build-binary-fixtures.js} 生成、提交进仓库）。 */
    private static final String FIXTURES = "/fixtures/";

    /** B 段只有 {@code xlsx} 一段。 */
    public static final String SECTION = "xlsx";

    /** 生成器把 Node 的 {@code Date} 钉成的固定时刻（与 core 那份同一个值）。 */
    public static final String FIXED_NOW = "2026-11-11T01:02:03.456Z";

    /** {@link #FIXED_NOW} 的毫秒数。 */
    public static final long FIXED_MILLIS = 1794358923456L;

    /** B 段用例数（与 golden 自带的 {@code caseCounts} 双向守卫）。 */
    public static final int TOTAL = 40;

    /** 机械抽取串的数量（16 条，见 {@code dump-vectorqa.js} 的 {@code serverSources}）。 */
    public static final int SOURCE_COUNT = 16;

    // ── 机械抽取的 Node 源码串（逐字，含 TAB 与反斜杠）──
    //
    // 为什么要这么笨地把 Node 的源码行抄成 Java 常量：B 段的语义**几乎全在
    // node_modules/xlsx/xlsx.js 里**（workbook.js 自己只有 3 行），Node 侧一升级 xlsx，
    // 这些串就变 ⇒ golden 变 ⇒ 这里红。这是「依赖升级导致对拍漂移」的唯一早期信号
    // （台账 #225 立的纪律 10：对拍第三方依赖时把依赖内部关键函数原文抠进 golden）。
    //
    // 16 条里 **12 条抠自 node_modules/xlsx/xlsx.js**、2 条抠自 workbook.js、2 条抠自
    // routes/vector-qa.js（那两条钉的是「XLSX_MAGIC 守卫在 readWorkbook 之前」这个
    // **可达性前提**——B3 组那八条分叉之所以能接受，全靠它）。
    //
    // 最后 3 条（DIM_REGEX / DIM_WINDOW / DIM_VALIDITY）钉的是台账 **#232**：
    // sheet['!ref'] 的采纳规则**三条全在 xlsx.js 里**，而 !ref 决定 sheet_to_json 的
    // 整个输出形状。这一批之所以能发现 #232，正是因为 2D-2 的 /parse-document 出口把
    // 「1×1 全空」与「零行」压成了同一个产物；把规则原文抠进 golden 之后，宿主一升级
    // xlsx 就立刻红，不必再等下一个「直接暴露 AOA」的出口出现。

    public static final String READ_WORKBOOK_SOURCE =
            "function readWorkbook(buffer) {\n  const wb = XLSX.read(buffer, { type: 'buffer' });\n  const sheets = wb.SheetNames.map((name) => {\n    const aoa = XLSX.utils.sheet_to_json(wb.Sheets[name], { header: 1, defval: '' });\n    return { name, headers: (aoa[0] || []).map((v) => String(v).trim()), rows: aoa.slice(1) };\n  });\n  return { sheets };\n}\n";
    public static final String ROUTE_MAGIC_GUARD_SOURCE =
            "  if (ext === '.xlsx' && !buffer.subarray(0, 4).equals(XLSX_MAGIC)) throw fail('VECTOR_QA_PARSE_FAILED', '不是有效的 xlsx 文件');\n";
    public static final String ROUTE_DISPATCH_SOURCE =
            "    return ext === '.csv' ? readCsv(buffer) : readWorkbook(buffer);\n";
    public static final String FIRST_BYTE_BUFFER_SOURCE =
            "\t\tcase 'buffer': return [f[0], f[1], f[2], f[3], f[4], f[5], f[6], f[7]];\n";
    public static final String READ_SYNC_DISPATCH_SOURCE =
            "\tswitch((n = firstbyte(d, o))[0]) {\n\t\tcase 0xD0: if(n[1] === 0xCF && n[2] === 0x11 && n[3] === 0xE0 && n[4] === 0xA1 && n[5] === 0xB1 && n[6] === 0x1A && n[7] === 0xE1) return read_cfb(CFB.read(d, o), o); break;\n\t\tcase 0x09: if(n[1] <= 0x08) return parse_xlscfb(d, o); break;\n\t\tcase 0x3C: return parse_xlml(d, o);\n\t\tcase 0x49:\n\t\t\tif(n[1] === 0x49 && n[2] === 0x2a && n[3] === 0x00) throw new Error(\"TIFF Image File is not a spreadsheet\");\n\t\t\tif(n[1] === 0x44) return read_wb_ID(d, o);\n\t\t\tbreak;\n\t\tcase 0x54: if(n[1] === 0x41 && n[2] === 0x42 && n[3] === 0x4C) return DIF.to_workbook(d, o); break;\n\t\tcase 0x50: return (n[1] === 0x4B && n[2] < 0x09 && n[3] < 0x09) ? read_zip(d, o) : read_prn(data, d, o, str);\n\t\tcase 0xEF: return n[3] === 0x3C ? parse_xlml(d, o) : read_prn(data, d, o, str);\n\t\tcase 0xFF:\n\t\t\tif(n[1] === 0xFE) { return read_utf16(d, o); }\n\t\t\telse if(n[1] === 0x00 && n[2] === 0x02 && n[3] === 0x00) return WK_.to_workbook(d, o);\n\t\t\tbreak;\n\t\tcase 0x00:\n\t\t\tif(n[1] === 0x00) {\n\t\t\t\tif(n[2] >= 0x02 && n[3] === 0x00) return WK_.to_workbook(d, o);\n\t\t\t\tif(n[2] === 0x00 && (n[3] === 0x08 || n[3] === 0x09)) return WK_.to_workbook(d, o);\n\t\t\t}\n\t\t\tbreak;\n\t\tcase 0x03: case 0x83: case 0x8B: case 0x8C: return DBF.to_workbook(d, o);\n\t\tcase 0x7B: if(n[1] === 0x5C && n[2] === 0x72 && n[3] === 0x74) return RTF.to_workbook(d, o); break;\n\t\tcase 0x0A: case 0x0D: case 0x20: return read_plaintext_raw(d, o);\n\t\tcase 0x89: if(n[1] === 0x50 && n[2] === 0x4E && n[3] === 0x47) throw new Error(\"PNG Image File is not a spreadsheet\"); break;\n\t}\n\tif(DBF_SUPPORTED_VERSIONS";
    public static final String JSON_ROW_RAW_PICK_SOURCE =
            "\t\t\t\trow[hdr[C]] = raw && (val.t !== \"n\" || (val.t === \"n\" && o.rawNumbers !== false)) ? v : format_cell(val,v,o);\n";
    public static final String JSON_ROW_DEFVAL_SOURCE =
            "\t\t\tif(defval === undefined) continue;\n\t\t\tif(hdr[C] != null) { row[hdr[C]] = defval; }\n\t\t\tcontinue;\n";
    public static final String JSON_ROW_ERROR_SOURCE =
            "\t\t\tcase 'e': v = (v == 0 ? null : void 0); break;\n";
    public static final String JSON_ROW_BLANKROWS_SOURCE =
            "\t\tif((row.isempty === false) || (header === 1 ? o.blankrows !== false : !!o.blankrows)) out[outi++] = row.row;\n";
    public static final String SHEET_TO_JSON_NO_REF_SOURCE =
            "\tif(sheet == null || sheet[\"!ref\"] == null) return [];\n";
    public static final String HEADER_TRIM_SOURCE =
            "headers: (aoa[0] || []).map((v) => String(v).trim()), rows: aoa.slice(1) }";
    public static final String DSV_TYPE_GUESS_SOURCE =
            "\t\t\telse if(s == \"TRUE\") { cell.t = 'b'; cell.v = true; }\n\t\t\telse if(s == \"FALSE\") { cell.t = 'b'; cell.v = false; }\n\t\t\telse if(!isNaN(v = fuzzynum(s))) { cell.t = 'n'; if(o.cellText !== false) cell.w = s; cell.v = v; }\n\t\t\telse if(!isNaN(fuzzydate(s).getDate()) || _re && s.match(_re)) {\n\t\t\t\tcell.z = o.dateNF || table_fmt[14];\n\t\t\t\tvar k = 0;\n\t\t\t\tif(_re && s.match(_re)){ s=dateNF_fix(s, o.dateNF, (s.match(_re)||[])); k=1; }\n\t\t\t\tif(o.cellDates) { cell.t = 'd'; cell.v = parseDate(s, k); }\n\t\t\t\telse { cell.t = 'n'; cell.v = datenum(parseDate(s, k)); }\n\t\t\t\tif(o.cellText !== false) cell.w = SSF_format(cell.z, cell.v instanceof Date ? datenum(cell.v):cell.v);\n\t\t\t\tif(!o.cellNF) delete cell.z;\n\t\t\t} else {\n\t\t\t\tcell.t = 's';\n\t\t\t\tcell.v = s;\n\t\t\t}\n";
    public static final String SET_TEXT_ARR_SOURCE =
            "\tfunction set_text_arr(data, arr, R, C, o) {\n\t\tif(o.raw) arr[R][C] = data;\n\t\telse if(data === \"\"){/* empty */}\n\t\telse if(data === 'TRUE') arr[R][C] = true;\n\t\telse if(data === 'FALSE') arr[R][C] = false;\n\t\telse if(!isNaN(fuzzynum(data))) arr[R][C] = fuzzynum(data);\n\t\telse if(!isNaN(fuzzydate(data).getDate())) arr[R][C] = parseDate(data);\n\t\telse arr[R][C] = data;\n\t}\n";

    /** {@code xlsx.js} 的 {@code dimregex}：引号里**必须有冒号**（台账 #232 ①）。 */
    public static final String DIM_REGEX_SOURCE =
            "var dimregex = /\"(\\w*:\\w*)\"/;\n";

    /** {@code parse_ws_xml} 只在 {@code <dimension} 起的 50 个字符里找 ref（台账 #232 ②）。 */
    public static final String DIM_WINDOW_SOURCE =
            "\t\tvar ref = data1.slice(ridx,ridx+50).match(dimregex);\n\t\tif(ref) parse_ws_xml_dim(s, ref[1]);\n";

    /** {@code parse_ws_xml_dim} 的合法性检查：{@code s.r<=e.r && s.c<=e.c}（台账 #232 ③）。 */
    public static final String DIM_VALIDITY_SOURCE =
            "function parse_ws_xml_dim(ws, s) {\n\tvar d = safe_decode_range(s);\n\tif(d.s.r<=d.e.r && d.s.c<=d.e.c && d.s.r>=0 && d.s.c>=0) ws[\"!ref\"] = encode_range(d);\n}\n";

    private static final Set<String> COVERED = new LinkedHashSet<>();

    private static JsonNode golden;

    private VectorQaWorkbookGolden() {
    }

    // ── 装载 ──

    public static JsonNode root() {
        if (golden == null) {
            try (InputStream stream = VectorQaWorkbookGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-vectorqa.js --server-out 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    public static JsonNode section() {
        JsonNode node = root().path(SECTION);
        assertThat(node.isObject()).as("golden.%s 应是对象", SECTION).isTrue();
        return node;
    }

    public static JsonNode record(String name) {
        JsonNode node = section().path(name);
        assertThat(node.isObject()).as("golden.%s.%s 应存在", SECTION, name).isTrue();
        return node;
    }

    /** golden 里的用例名，按生成器的写入序（也就是 {@code dump-vectorqa.js} 的声明序）。 */
    public static List<String> names() {
        List<String> names = new ArrayList<>();
        section().fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** 用例的入参（{@code args} 串解析后的节点）。 */
    public static JsonNode args(String name) {
        JsonNode raw = record(name).get("args");
        assertThat(raw).as("golden.%s.%s 缺 args 字段", SECTION, name).isNotNull();
        return Json.read(raw.asText());
    }

    /** 用例的期望产物（{@code JSON.stringify} 后的紧凑串）。 */
    public static String expected(String name) {
        JsonNode result = record(name).get("result");
        assertThat(result).as("golden.%s.%s 缺 result 字段（是 throws 用例？）", SECTION, name).isNotNull();
        assertThat(record(name).has("throws"))
                .as("golden.%s.%s 是 throws 用例，请用 assertThrowsAny", SECTION, name)
                .isFalse();
        return result.asText();
    }

    /** 用例的期望异常（{@code {name, message}}），message 是底层库措辞、只用于报错信息。 */
    public static JsonNode throwSpec(String name) {
        JsonNode spec = record(name).get("throws");
        assertThat(spec).as("golden.%s.%s 缺 throws 字段（是 result 用例？）", SECTION, name).isNotNull();
        return spec;
    }

    /**
     * 还原用例的输入字节。三种写法互斥（{@code fixture} / {@code bytes} / 都没有 ⇒ {@code null}）。
     *
     * @param name 用例名
     * @return 字节；{@code nonString} 那一支返回 {@code null}（Java 侧对位成 NPE）
     */
    public static byte[] bytes(String name) {
        JsonNode spec = args(name);
        if (spec.hasNonNull("fixture")) {
            return resource(FIXTURES + spec.get("fixture").asText());
        }
        if (spec.has("bytes")) {
            JsonNode array = spec.get("bytes");
            byte[] out = new byte[array.size()];
            for (int index = 0; index < out.length; index += 1) {
                out[index] = (byte) array.get(index).asInt();
            }
            return out;
        }
        if (spec.has("base64")) {
            return Base64.getDecoder().decode(spec.get("base64").asText());
        }
        assertThat(spec.has("nonString"))
                .as("golden.%s.%s 的 args 里没有 fixture / bytes / base64 / nonString", SECTION, name)
                .isTrue();
        assertThat(spec.get("nonString").isNull())
                .as("golden.%s.%s 的 nonString 应是 JSON null", SECTION, name)
                .isTrue();
        return null;
    }

    /** 顶层的机械抽取串（<b>纯字符串</b>，不是 JSON，不能用 {@link #args} 那套解析）。 */
    public static String compact(String key) {
        JsonNode node = root().path(key);
        assertThat(node.isTextual()).as("golden.%s 应是字符串", key).isTrue();
        return node.asText();
    }

    private static byte[] resource(String path) {
        try (InputStream stream = VectorQaWorkbookGolden.class.getResourceAsStream(path)) {
            assertThat(stream)
                    .as("%s 应由 parity/build-binary-fixtures.js 生成并提交到 test resources", path)
                    .isNotNull();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            stream.transferTo(buffer);
            return buffer.toByteArray();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    // ── 断言入口 ──

    /** 产物逐字全比（B 段没有时钟/随机源，不需要归一），并把该用例记进覆盖表。 */
    public static void assertCase(String name, JsonNode actual) {
        assertThat(Json.write(actual))
                .as("golden.%s.%s：产物逐字对拍", SECTION, name)
                .isEqualTo(expected(name));
        markCovered(name);
    }

    /**
     * 只断言「抛了没有」。B 段六个 throws 用例的 message 全是底层库措辞（jszip vs POI），
     * 逐字比等于比两个运行库的措辞——2D-2 的三个 corrupt 夹具同口径。
     */
    public static void assertThrowsAny(String name, ThrowingCallable body) {
        JsonNode spec = throwSpec(name);
        Throwable thrown = catchThrowable(body);
        assertThat(thrown)
                .as("golden.%s.%s 应抛（Node: %s: %s）", SECTION, name,
                        spec.path("name").asText(), spec.path("message").asText())
                .isNotNull();
        markCovered(name);
    }

    /**
     * 已登记的分叉：golden 记的是 <b>Node 成功返回</b>的产物，Java 侧刻意抛
     * {@link com.graphbuilder.core.vectorqa.VectorQaTextFormatException}。
     *
     * <p>两侧<b>同时</b>断言：① golden 那条确实是 result 用例（Node 没抛）；
     * ② Java 抛了，而且 {@code branch()} 就是 SheetJS 首字节分发落到的那一支。
     * 少任何一边，这条分叉就会悄悄变成「谁都没验过」。
     *
     * @param name           用例名
     * @param expectedBranch 期望的 {@code branch()}（{@code prn} / {@code xlml} / {@code utf16} …）
     * @param body           Java 侧调用
     */
    public static void assertDivergent(String name, String expectedBranch, ThrowingCallable body) {
        assertThat(record(name).has("result"))
                .as("golden.%s.%s 应是 Node 成功返回的 result 用例（分叉的前提）", SECTION, name)
                .isTrue();
        Throwable thrown = catchThrowable(body);
        assertThat(thrown)
                .as("golden.%s.%s：Java 侧应抛 VectorQaTextFormatException（Node 侧产物见 golden）",
                        SECTION, name)
                .isInstanceOf(com.graphbuilder.core.vectorqa.VectorQaTextFormatException.class);
        assertThat(((com.graphbuilder.core.vectorqa.VectorQaTextFormatException) thrown).branch())
                .as("golden.%s.%s 的 SheetJS 分支名", SECTION, name)
                .isEqualTo(expectedBranch);
        markCovered(name);
    }

    public static void markCovered(String name) {
        COVERED.add(name);
    }

    /**
     * 覆盖守卫（双向）：golden 的每个键都必须被断言过，Java 侧也不能断言 golden 里没有的名字。
     * 新增 golden 用例而忘了对拍会红；删掉一个断言也会红。
     */
    public static void assertCovered() {
        List<String> missing = new ArrayList<>();
        section().fieldNames().forEachRemaining(name -> {
            if (!COVERED.contains(name)) {
                missing.add(name);
            }
        });
        assertThat(missing).as("golden.%s 里有未对拍的用例", SECTION).isEmpty();
        List<String> unknown = new ArrayList<>();
        COVERED.forEach(name -> {
            if (!section().has(name)) {
                unknown.add(name);
            }
        });
        assertThat(unknown).as("Java 侧断言了 golden.%s 里不存在的用例", SECTION).isEmpty();
        assertThat(COVERED).as("B 段用例数").hasSize(TOTAL);
    }

    /**
     * 16 条机械抽取串逐字比对 + 顶层标量。
     *
     * <p>⚠ 这些串里的 TAB 是 xlsx.js 原文的缩进，抠的时候**连缩进一起抠**（#225 的教训：
     * 漏了缩进就等于把「Node 改了缩进」也判成漂移，噪音太大；反过来，带上缩进才能钉住
     * 「Node 把这个函数搬进了另一层嵌套」这种真实改动）。
     */
    public static void assertSources() {
        assertThat(compact("readWorkbookSource")).isEqualTo(READ_WORKBOOK_SOURCE);
        assertThat(compact("routeMagicGuardSource")).isEqualTo(ROUTE_MAGIC_GUARD_SOURCE);
        assertThat(compact("routeDispatchSource")).isEqualTo(ROUTE_DISPATCH_SOURCE);
        assertThat(compact("firstByteBufferSource")).isEqualTo(FIRST_BYTE_BUFFER_SOURCE);
        assertThat(compact("readSyncDispatchSource")).isEqualTo(READ_SYNC_DISPATCH_SOURCE);
        assertThat(compact("jsonRowRawPickSource")).isEqualTo(JSON_ROW_RAW_PICK_SOURCE);
        assertThat(compact("jsonRowDefvalSource")).isEqualTo(JSON_ROW_DEFVAL_SOURCE);
        assertThat(compact("jsonRowErrorSource")).isEqualTo(JSON_ROW_ERROR_SOURCE);
        assertThat(compact("jsonRowBlankrowsSource")).isEqualTo(JSON_ROW_BLANKROWS_SOURCE);
        assertThat(compact("sheetToJsonNoRefSource")).isEqualTo(SHEET_TO_JSON_NO_REF_SOURCE);
        assertThat(compact("headerTrimSource")).isEqualTo(HEADER_TRIM_SOURCE);
        assertThat(compact("dsvTypeGuessSource")).isEqualTo(DSV_TYPE_GUESS_SOURCE);
        assertThat(compact("setTextArrSource")).isEqualTo(SET_TEXT_ARR_SOURCE);
        assertThat(compact("dimRegexSource")).isEqualTo(DIM_REGEX_SOURCE);
        assertThat(compact("dimWindowSource")).isEqualTo(DIM_WINDOW_SOURCE);
        assertThat(compact("dimValiditySource")).isEqualTo(DIM_VALIDITY_SOURCE);
        // 条数本身也要钉：生成器少抠一条，上面就少一行断言，两边一起悄悄变短
        long count = 0;
        for (java.util.Iterator<String> it = root().fieldNames(); it.hasNext(); ) {
            if (it.next().endsWith("Source")) {
                count += 1;
            }
        }
        assertThat((int) count).as("机械抽取串的条数").isEqualTo(SOURCE_COUNT);
    }

    /** golden 自带的计数、生成器名与批次号（防止「跑的是另一份 golden」）。 */
    public static void assertTotal() {
        assertThat((int) root().path("caseCounts").path("total").asDouble())
                .as("golden.caseCounts.total 应等于 B 段用例数")
                .isEqualTo(section().size())
                .isEqualTo(TOTAL);
        assertThat((int) root().path("caseCounts").path(SECTION).asDouble()).isEqualTo(TOTAL);
        assertThat(root().path("generator").asText()).isEqualTo("dump-vectorqa.js");
        assertThat(root().path("phase").asText()).isEqualTo("V2b");
        assertThat(root().path("fixedNow").asText()).isEqualTo(FIXED_NOW);
        assertThat(root().path("fixedMillis").asLong()).isEqualTo(FIXED_MILLIS);
        assertThat(root().path("fixtureDir").asText())
                .isEqualTo("graph-builder-server/src/test/resources/fixtures");
    }
}

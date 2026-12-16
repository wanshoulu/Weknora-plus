// A13 干跑（docs/07-milvus-keyword-recall.md §10.4 ⑤）：用真实生产源表走**真实 Java 代码路径**
// 验证词表 14 个字段的长度 / 容量上限，零超限即通过。⚠ 本文件不在任何 Maven 源码根下，不参与构建。
//
// 链路（与生产 /parse-document + /extract 完全一致，零 LLM）：
//   xlsx --POI--> CSV 文本 --IdTreeMapper.parseTabularSections--> 表格区段
//        --detectIdTreeColumns + buildDocumentFromIdTree(template)--> GraphDocument
//        --TreeRows.buildTreeRows / buildSceneRows--> sceneMeta.rows + cypherIdByDocId
//        --LexiconRows.build--> 1827 个词表实体（内部完成 §3.5 的全部字节级校验）
//
// 编译 + 运行（在仓库根目录）：
//   mvn -B -o -q -pl graph-builder-core dependency:build-classpath -Dmdep.outputFile=/tmp/gbj-cp.txt
//   POI=$(find ~/.m2/repository \( -name 'poi-5.3.0.jar' -o -name 'poi-ooxml-5.3.0.jar' \
//        -o -name 'poi-ooxml-lite-5.3.0.jar' -o -name 'xmlbeans-5.3.0.jar' -o -name 'commons-compress-1.28.0.jar' \
//        -o -name 'commons-collections4-4.4.jar' -o -name 'commons-io-2.16.1.jar' -o -name 'SparseBitSet-1.3.jar' \
//        -o -name 'curvesapi-1.08.jar' -o -name 'log4j-api-2.24.3.jar' \) | tr '\n' ':')
//   CP="graph-builder-core/target/classes:graph-builder-server/target/classes:$(cat /tmp/gbj-cp.txt):$POI"
//   javac -nowarn -cp "$CP" -d /tmp/a13 scripts/A13LexiconDryRun.java
//   java -cp "/tmp/a13:$CP" A13LexiconDryRun '<源表.xlsx>' '<graphId>' 'data/graph-builder-templates/template.intent.v4.json'
//
// ⚠ 第 3 个参数（模板）**必须给**：`scenes` 属性只在模板声明了它时才写（IdTreeMapper.java:670 的
//   `declared.contains("scenes")`），template=null 时回落 DEFAULT_DECLARED（不含 scenes）⇒ 词表行数会是 0。
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.LexiconRows;
import com.graphbuilder.core.backend.TreeRows;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.projection.IdTreeMapper;
import com.graphbuilder.server.adapter.PoiXlsxTextExtractor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A13 干跑（走真实 Java 代码路径）：真实生产源表 → LexiconRows 的全量长度 / 容量校验。 */
public final class A13LexiconDryRun {

    public static void main(String[] args) throws Exception {
        Path xlsx = Path.of(args[0]);
        String graphId = args.length > 1 ? args[1] : "org/mobilebank/lexicon-a13/org-graph-v1";
        String fileName = xlsx.getFileName().toString();
        JsonNode template = args.length > 2 && !args[2].isEmpty()
                ? Json.read(Files.readString(Path.of(args[2]))) : NullNode.getInstance();
        System.out.println("[0] template = " + (template.isNull() ? "<null>" : args[2]));

        byte[] bytes = Files.readAllBytes(xlsx);
        PoiXlsxTextExtractor.Extracted extracted = new PoiXlsxTextExtractor().extract(bytes, "xlsx");
        System.out.println("[1] xlsx 读取 OK: format=" + extracted.format()
                + " textChars=" + extracted.text().length() + " sheets=" + extracted.sheets().size());

        ArrayNode sections = IdTreeMapper.parseTabularSections(extracted.text());
        System.out.println("[2] parseTabularSections → " + sections.size() + " 个表格区段");

        int built = 0;
        for (JsonNode section : sections) {
            JsonNode headers = section.get("headers");
            JsonNode rows = section.get("rows");
            ObjectNode columns = IdTreeMapper.detectIdTreeColumns(headers);
            String sheetName = section.get("name") == null ? "" : section.get("name").asText("");
            if (columns == null || rows == null || rows.size() < 2) {
                System.out.println("    - 跳过区段「" + sheetName + "」（非 ID 树表 / 行不足）");
                continue;
            }
            System.out.println("    - 区段「" + sheetName + "」headers=" + headers.size() + " rows=" + rows.size());
            ObjectNode options = Json.obj();
            options.set("rows", rows);
            options.set("columns", columns);
            options.set("template", template);
            options.put("fileName", fileName);
            options.put("sheetName", sheetName);
            ObjectNode result = IdTreeMapper.buildDocumentFromIdTree(options);
            JsonNode document = result.get("document");
            if (document == null || document.isNull() || !document.has("nodes") || document.get("nodes").size() == 0) {
                System.out.println("      ⚠ 投影未产出节点，跳过");
                continue;
            }
            built += 1;
            report(sheetName, document, graphId);
        }
        System.out.println("[3] 成功建树的区段数 = " + built);
    }

    private static void report(String sheetName, JsonNode document, String graphId) {
        System.out.println("=== 区段「" + sheetName + "」 nodes=" + document.get("nodes").size()
                + " edges=" + (document.has("edges") ? document.get("edges").size() : 0));
        TreeRows.TreeResult tree = TreeRows.buildTreeRows(document, graphId, NullNode.getInstance());
        TreeRows.SceneResult scenes = TreeRows.buildSceneRows(document, graphId);
        ArrayNode rows = scenes.rows();
        System.out.println("    sceneMeta.rows = " + rows.size() + "（= 词表行数期望值）"
                + " cypherIdByDocId = " + tree.cypherIdByDocId().size());

        ArrayNode entities;
        try {
            entities = LexiconRows.build(document, graphId, rows, tree.cypherIdByDocId(),
                    LexiconRows.DEFAULT_PLACEHOLDER_DIM);
        } catch (RuntimeException failure) {
            System.out.println("    🔴 LexiconRows.build 抛错: " + failure.getClass().getSimpleName()
                    + ": " + failure.getMessage());
            return;
        }
        System.out.println("    ✅ LexiconRows.build 零抛错，实体数 = " + entities.size());

        Map<String, Integer> maxBytes = new LinkedHashMap<>();
        Map<String, Integer> maxCount = new LinkedHashMap<>();
        Map<String, Integer> maxElemBytes = new LinkedHashMap<>();
        int emptyArrays = 0;
        int arrayTotal = 0;
        for (JsonNode entity : entities) {
            for (String field : LexiconRows.LEXICON_ENTITY_FIELDS) {
                JsonNode value = entity.get(field);
                if (value == null || value.isNull()) {
                    continue;
                }
                if (value.isArray()) {
                    if (LexiconRows.PLACEHOLDER_VECTOR_FIELD.equals(field)) {
                        continue;
                    }
                    arrayTotal += value.size();
                    if (value.size() == 0) {
                        emptyArrays += 1;
                    }
                    maxCount.merge(field, value.size(), Math::max);
                    for (JsonNode element : value) {
                        maxElemBytes.merge(field, LexiconRows.utf8Length(element.asText("")), Math::max);
                    }
                } else if (value.isTextual()) {
                    maxBytes.merge(field, LexiconRows.utf8Length(value.asText()), Math::max);
                }
            }
        }

        System.out.println("    -- 标量字段：实测最大 UTF-8 字节 / 上限 --");
        for (Map.Entry<String, Integer> entry : maxBytes.entrySet()) {
            Integer limit = LexiconRows.LEXICON_MAX_LENGTH.get(entry.getKey());
            System.out.printf("       %-22s %7d / %-7s 余量 %s%n", entry.getKey(), entry.getValue(),
                    limit == null ? "?" : limit, limit == null ? "?" : (limit - entry.getValue()) + " 字节");
        }
        System.out.println("    -- 数组字段：实测最大元素个数 / 上限，最大元素字节 / 上限 --");
        for (String field : LexiconRows.LEXICON_ARRAY_FIELDS) {
            System.out.printf("       %-22s count %5d / %-5d  elemBytes %6d / %d%n", field,
                    maxCount.getOrDefault(field, 0), LexiconRows.ARRAY_MAX_CAPACITY,
                    maxElemBytes.getOrDefault(field, 0), LexiconRows.ARRAY_ELEMENT_MAX_LENGTH);
        }
        System.out.println("    -- 汇总 --");
        System.out.println("       数组字段实例总数 = " + (entities.size() * LexiconRows.LEXICON_ARRAY_FIELDS.size())
                + "，其中空数组 [] = " + emptyArrays + "，元素总数 = " + arrayTotal);
        List<String> keys = new java.util.ArrayList<>();
        if (entities.size() > 0) {
            entities.get(0).fieldNames().forEachRemaining(keys::add);
        }
        System.out.println("       实体键序 = " + keys);
        System.out.println("       键序与 LEXICON_ENTITY_FIELDS 一致 = "
                + keys.equals(LexiconRows.LEXICON_ENTITY_FIELDS));
    }
}

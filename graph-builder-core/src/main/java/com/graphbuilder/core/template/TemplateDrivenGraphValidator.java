package com.graphbuilder.core.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 模板驱动的骨架校验器（错误码 {@code GEN_*}）。
 *
 * <p>移植自 {@code tools/template-driven-graph-validator.js}。职责边界与 Node 侧一致：
 * 只做骨架检查（文档对象、nodes/edges 数组、id/type/source/target 非空、id 唯一、
 * 类型属于模板、按 validation_rules 禁自环、边端点存在）；字段必填/类型/端点类型约束
 * 由 {@link X6GraphTemplateValidator} 负责，两者不重复实现。
 *
 * <p>发布门禁要求两关同时通过（见 docs/architecture.md §5）。
 *
 * <p>{@code GEN_*} 问题一律**不带 path**：Node 侧这个文件推入的是 {@code {code, message}} 两键对象，
 * 定位信息已经写在 message 里（{@code nodes[1]: 未知节点类型 X}）。带 path 的是另一个校验器
 * {@link X6GraphTemplateValidator}，两者形状不同，前端据此区分来源。
 */
public final class TemplateDrivenGraphValidator {

    private TemplateDrivenGraphValidator() {
    }

    public static ValidationReport validate(JsonNode document, JsonNode template) {
        ValidationReport report = new ValidationReport();
        if (!JsonValues.isObject(document)) {
            return report.error("GEN_DOC_NOT_OBJECT", "文档不是对象");
        }
        JsonNode rawNodes = document.get("nodes");
        JsonNode rawEdges = document.get("edges");
        if (!JsonValues.isArray(rawNodes) || !JsonValues.isArray(rawEdges)) {
            return report.error("GEN_NODES_EDGES_ARRAY", "nodes/edges 必须是数组");
        }

        List<String> nodeTypes = typeNames(template.get("node_types"));
        List<String> edgeTypes = typeNames(template.get("edge_types"));
        JsonNode validationRules = template.get("validation_rules");
        boolean allowSelfLoop = JsonValues.isObject(validationRules)
                && JsonValues.booleanValue(validationRules.get("allow_self_loop"));

        Set<String> nodeIds = new HashSet<>();
        for (int index = 0; index < rawNodes.size(); index += 1) {
            JsonNode node = rawNodes.get(index);
            String prefix = "nodes[" + index + "]";
            if (!JsonValues.isObject(node) || JsonValues.trimmedField(node, "id").isEmpty()
                    || JsonValues.trimmedField(node, "type").isEmpty()) {
                report.error("GEN_NODE_INVALID", prefix + ": 缺少 id/type");
                continue;
            }
            String type = JsonValues.asText(node.get("type"));
            if (!nodeTypes.contains(type)) {
                report.error("GEN_NODE_UNKNOWN_TYPE", prefix + ": 未知节点类型 " + type);
                continue;
            }
            String id = JsonValues.asText(node.get("id"));
            if (nodeIds.contains(id)) {
                report.error("GEN_NODE_ID_DUP", prefix + ": 节点 id 重复 " + id);
            }
            nodeIds.add(id);
            JsonNode properties = node.get("properties");
            if (properties != null && !properties.isNull() && !JsonValues.isObject(properties)) {
                report.error("GEN_NODE_PROPERTIES_INVALID", prefix + ": properties 必须是对象");
            }
        }

        Set<String> edgeIds = new HashSet<>();
        for (int index = 0; index < rawEdges.size(); index += 1) {
            JsonNode edge = rawEdges.get(index);
            String prefix = "edges[" + index + "]";
            if (!JsonValues.isObject(edge) || JsonValues.trimmedField(edge, "id").isEmpty()
                    || JsonValues.trimmedField(edge, "type").isEmpty()
                    || JsonValues.trimmedField(edge, "source").isEmpty()
                    || JsonValues.trimmedField(edge, "target").isEmpty()) {
                report.error("GEN_EDGE_INVALID", prefix + ": 缺少 id/type/source/target");
                continue;
            }
            String type = JsonValues.asText(edge.get("type"));
            if (!edgeTypes.contains(type)) {
                report.error("GEN_EDGE_UNKNOWN_TYPE", prefix + ": 未知边类型 " + type);
                continue;
            }
            String id = JsonValues.asText(edge.get("id"));
            if (edgeIds.contains(id)) {
                report.error("GEN_EDGE_ID_DUP", prefix + ": 边 id 重复 " + id);
            }
            edgeIds.add(id);
            String source = JsonValues.asText(edge.get("source"));
            String target = JsonValues.asText(edge.get("target"));
            if (source.equals(target) && !allowSelfLoop) {
                report.error("GEN_EDGE_SELF_LOOP", prefix + ": 自环边 " + source);
            }
            if (!nodeIds.contains(source) || !nodeIds.contains(target)) {
                report.error("GEN_EDGE_ENDPOINT_MISSING",
                        prefix + ": 端点不存在 " + source + " → " + target);
            }
        }

        if (report.valid() && rawNodes.size() == 0) {
            report.warn("GEN_WARN_EMPTY_GRAPH", "图谱为空（0 节点）");
        }
        return report;
    }

    /**
     * 工厂：按模板文件路径创建校验器（模板惰性加载并缓存），
     * 对应 Node 侧 {@code createTemplateDrivenValidator(templatePath)}。
     */
    public static DocumentValidator forTemplateFile(Path templatePath) {
        return document -> validate(document, loadTemplate(templatePath));
    }

    public static JsonNode loadTemplate(Path templatePath) {
        try {
            return Json.read(Files.readString(templatePath));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        } catch (UncheckedIOException error) {
            throw error;
        }
    }

    private static List<String> typeNames(JsonNode types) {
        List<String> names = new ArrayList<>();
        if (JsonValues.isArray(types)) {
            for (JsonNode item : types) {
                names.add(JsonValues.asText(item.get("type")));
            }
        }
        return names;
    }

    /** 资产校验器函数式接口：输入文档，输出骨架校验报告。 */
    public interface DocumentValidator {
        ValidationReport validate(JsonNode document);
    }
}

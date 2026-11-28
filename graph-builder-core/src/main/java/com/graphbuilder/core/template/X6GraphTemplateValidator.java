package com.graphbuilder.core.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 模板驱动校验器 —— 校验规则的唯一权威实现。
 *
 * <p>逐语义移植自 {@code tools/x6-graph-template-validator.js}（Node 侧同样是「唯一权威」，
 * 见 docs/architecture.md §6）。移植纪律：
 * <ul>
 *   <li>错误码、错误文案、path 表达式一律照抄，前端与契约测试按 code 断言；</li>
 *   <li>三段管线顺序不可调整：骨架（ID/类型/孤儿/自环）→ 字段（必填/类型/枚举/禁模板外字段）→ 条件必填；</li>
 *   <li>{@code isFilled} 语义：{@code false} 布尔算已填，仅 {@code undefined/null/''} 算缺失；</li>
 *   <li>{@code mock:*} 占位只给 warning，不阻断。</li>
 * </ul>
 *
 * <p>与 JS 的已知差异：正则由 {@link Pattern} 编译，个别 JS 专有语法（如命名捕获组的
 * {@code (?<name>)} 之外的方言）可能编译失败并被判为 {@code FIELD_PATTERN_INVALID}；
 * 模板库现存正则均为通用子集，parity 测试会锁住这一点。
 */
public final class X6GraphTemplateValidator {

    private static final Set<String> FIELD_TYPES = Set.of(
            "string", "multiline", "number", "boolean", "date", "enum",
            "multi_enum", "tags", "url", "scenes_array");

    private static final Set<String> FIELD_KEYS = Set.of(
            "field_id", "key", "label", "data_type", "type", "required", "default",
            "options", "constraints", "semantics", "status", "order", "description", "item_schema");

    private static final Set<String> CONSTRAINT_KEYS = Set.of("unique", "pattern", "min", "max");

    /** 顺序即报错顺序，必须与 JS 的 Set 插入序一致。 */
    private static final List<String> SEMANTIC_KEYS = List.of("primary_label", "searchable", "filterable", "sensitive");
    private static final List<String> VALIDATION_RULE_KEYS =
            List.of("unique_node_ids", "unique_edge_ids", "no_orphan_edges", "allow_self_loop");

    private static final Map<String, String> FULFILLMENT_REF_FIELD = Map.of(
            "query", "query_ref",
            "menu", "menu_ref",
            "skill", "skill_ref",
            "workflow", "workflow_ref",
            "agent", "agent_ref");

    private static final Set<String> MAPPING_FULFILLMENT_KINDS = Set.of("query", "skill", "workflow", "agent");
    private static final Pattern MOCK_REF = Pattern.compile("^mock:");
    private static final Pattern MOCK_PATH = Pattern.compile("^/mock/");

    private X6GraphTemplateValidator() {
    }

    // ── 对外入口 ──

    public static ValidationReport validateTemplate(JsonNode template) {
        ValidationReport report = new ValidationReport();
        try {
            validateTemplateInternal(template, report);
        } catch (RuntimeException error) {
            report.error("VALIDATION_INPUT_INVALID", "模板包含无法校验的畸形数据", "");
        }
        return report;
    }

    public static ValidationReport validateGraph(JsonNode template, JsonNode graph) {
        ValidationReport templateReport = validateTemplate(template);
        if (!templateReport.valid()) {
            return ValidationReport.from(templateReport);
        }
        ValidationReport report = new ValidationReport();
        try {
            validateGraphAgainstMaps(template, graph, report, "graph");
        } catch (RuntimeException error) {
            report.error("VALIDATION_INPUT_INVALID", "图包含无法校验的畸形数据", "graph");
        }
        return report;
    }

    public static JsonNode assertGraph(JsonNode template, JsonNode graph) {
        ValidationReport report = validateGraph(template, graph);
        if (!report.valid()) {
            throw new GraphBuilderException("GRAPH_VALIDATION_FAILED", "图谱校验失败")
                    .withValidation(Json.mapper().valueToTree(report));
        }
        return graph;
    }

    // ── 模板校验 ──

    private static void validateTemplateInternal(JsonNode template, ValidationReport report) {
        if (!JsonValues.isObject(template)) {
            report.error("TEMPLATE_INVALID", "模板必须是对象", "");
            return;
        }
        requireText(report, template, "template_id", "TEMPLATE_ID_REQUIRED", "template_id");
        requireText(report, template, "template_version", "TEMPLATE_VERSION_REQUIRED", "template_version");
        requireText(report, template, "name", "TEMPLATE_NAME_REQUIRED", "name");
        requireText(report, template, "description", "TEMPLATE_DESCRIPTION_REQUIRED", "description");

        String origin = JsonValues.asText(template.get("origin"));
        if (!"builtin".equals(origin) && !"custom".equals(origin)) {
            report.error("TEMPLATE_ORIGIN_INVALID", "origin 必须是 builtin 或 custom", "origin");
        }
        JsonNode parentId = template.get("parent_template_id");
        if (!JsonValues.has(template, "parent_template_id")
                || (!parentId.isNull() && !JsonValues.text(parentId))) {
            report.error("PARENT_TEMPLATE_ID_INVALID", "parent_template_id 必须是字符串或 null", "parent_template_id");
        }
        if (!JsonValues.isArray(template.get("node_types"))) {
            report.error("NODE_TYPES_INVALID", "node_types 必须是数组", "node_types");
        }
        if (!JsonValues.isArray(template.get("edge_types"))) {
            report.error("EDGE_TYPES_INVALID", "edge_types 必须是数组", "edge_types");
        }

        Set<String> typeIds = new HashSet<>();
        List<JsonNode> nodeTypes = arrayItems(template.get("node_types"));
        for (int index = 0; index < nodeTypes.size(); index += 1) {
            String path = "node_types[" + index + "]";
            JsonNode raw = nodeTypes.get(index);
            if (!JsonValues.isObject(raw)) {
                report.error("NODE_TYPE_INVALID", "节点类型必须是对象且数组不能有空洞", path);
                continue;
            }
            String type = JsonValues.trimmedField(raw, "type");
            if (type.isEmpty()) {
                report.error("TYPE_ID_REQUIRED", "类型 ID 为必填项", path + ".type");
            } else if (typeIds.contains(type)) {
                report.error("TYPE_ID_DUPLICATE", "类型 ID 重复：" + type, path + ".type");
            } else {
                typeIds.add(type);
            }
            requireText(report, raw, "label", "TYPE_LABEL_REQUIRED", path + ".label");
            JsonNode style = raw.get("style");
            String shape = JsonValues.trimmedField(style, "shape");
            if (!JsonValues.isObject(style) || !JsonValues.text(style.get("color"))
                    || !("rect".equals(shape) || "diamond".equals(shape))) {
                report.error("NODE_STYLE_INVALID", "节点 style 必须包含 color 和 rect/diamond shape", path + ".style");
            }
            validateFields(report, raw.get("fields"), path + ".fields");
        }

        List<JsonNode> edgeTypes = arrayItems(template.get("edge_types"));
        for (int index = 0; index < edgeTypes.size(); index += 1) {
            String path = "edge_types[" + index + "]";
            JsonNode raw = edgeTypes.get(index);
            if (!JsonValues.isObject(raw)) {
                report.error("EDGE_TYPE_INVALID", "关系类型必须是对象且数组不能有空洞", path);
                continue;
            }
            String type = JsonValues.trimmedField(raw, "type");
            if (type.isEmpty()) {
                report.error("TYPE_ID_REQUIRED", "类型 ID 为必填项", path + ".type");
            } else if (typeIds.contains(type)) {
                report.error("TYPE_ID_DUPLICATE", "类型 ID 重复：" + type, path + ".type");
            } else {
                typeIds.add(type);
            }
            requireText(report, raw, "label", "TYPE_LABEL_REQUIRED", path + ".label");
            JsonNode style = raw.get("style");
            if (!JsonValues.isObject(style) || !JsonValues.text(style.get("color"))) {
                report.error("EDGE_STYLE_INVALID", "关系 style 必须包含 color", path + ".style");
            }
            validateEndpointTypes(report, template, raw, path, "source_types");
            validateEndpointTypes(report, template, raw, path, "target_types");
            validateFields(report, raw.get("fields"), path + ".fields");
        }

        JsonNode validationRules = template.get("validation_rules");
        if (!JsonValues.isObject(validationRules)) {
            report.error("VALIDATION_RULES_INVALID", "validation_rules 必须是对象", "validation_rules");
        } else {
            for (String key : VALIDATION_RULE_KEYS) {
                if (!JsonValues.isBoolean(validationRules.get(key))) {
                    report.error("VALIDATION_RULE_INVALID", key + " 必须是布尔值", "validation_rules." + key);
                }
            }
        }

        JsonNode metadata = template.get("metadata");
        if (!JsonValues.isObject(metadata)) {
            report.error("METADATA_INVALID", "metadata 必须是对象", "metadata");
        } else {
            requireText(report, metadata, "created_at", "METADATA_CREATED_AT_REQUIRED", "metadata.created_at");
            requireText(report, metadata, "updated_at", "METADATA_UPDATED_AT_REQUIRED", "metadata.updated_at");
            if (JsonValues.has(metadata, "conditional_requirements")) {
                validateConditionalRuleDeclarations(report, metadata.get("conditional_requirements"), nodeTypes);
            }
        }

        JsonNode starterGraph = template.get("starter_graph");
        if (!JsonValues.isObject(starterGraph)) {
            report.error("STARTER_GRAPH_INVALID", "starter_graph 必须是对象", "starter_graph");
        } else {
            validateGraphAgainstMaps(template, starterGraph, report, "starter_graph");
        }
    }

    private static void validateConditionalRuleDeclarations(ValidationReport report, JsonNode requirements,
                                                            List<JsonNode> nodeTypes) {
        if (!JsonValues.isArray(requirements)) {
            report.error("CONDITIONAL_RULES_INVALID", "conditional_requirements 必须是非稀疏数组",
                    "metadata.conditional_requirements");
            return;
        }
        List<JsonNode> rules = arrayItems(requirements);
        for (int index = 0; index < rules.size(); index += 1) {
            String path = "metadata.conditional_requirements[" + index + "]";
            JsonNode rule = rules.get(index);
            if (!JsonValues.isObject(rule)) {
                report.error("CONDITIONAL_RULE_INVALID", "条件规则必须是对象", path);
                continue;
            }
            JsonNode definition = findNodeType(nodeTypes, JsonValues.asText(rule.get("node_type")));
            List<JsonNode> fields = definition == null ? List.of() : arrayItems(definition.get("fields"));
            Set<String> fieldKeys = new HashSet<>();
            for (JsonNode field : fields) {
                fieldKeys.add(JsonValues.asText(field.get("key")));
            }
            JsonNode whenField = findFieldByKey(fields, JsonValues.asText(rule.get("when_field")));
            String whenValue = JsonValues.asText(rule.get("when_value"));
            boolean whenValueKnown = !"enum".equals(fieldTypeText(whenField))
                    || containsText(whenField == null ? null : whenField.get("options"), whenValue);
            if (definition == null || whenField == null || whenValue.trim().isEmpty() || !whenValueKnown) {
                report.error("CONDITIONAL_RULE_INVALID", "条件规则的节点类型或触发字段无效", path);
                continue;
            }
            List<String> allOf = textKeys(rule.get("all_of"));
            List<String> anyOf = textKeys(rule.get("any_of"));
            List<String> combined = new ArrayList<>(allOf);
            combined.addAll(anyOf);
            boolean allDeclared = combined.stream().allMatch(key -> !key.trim().isEmpty() && fieldKeys.contains(key));
            if (combined.isEmpty() || !allDeclared) {
                report.error("CONDITIONAL_RULE_INVALID", "条件规则必须引用已声明的必填字段", path);
            }
        }
    }

    private static void validateEndpointTypes(ValidationReport report, JsonNode template, JsonNode edge,
                                              String path, String key) {
        String code = "source_types".equals(key) ? "EDGE_SOURCE_TYPES_INVALID" : "EDGE_TARGET_TYPES_INVALID";
        String unknownCode = "source_types".equals(key) ? "EDGE_SOURCE_TYPE_UNKNOWN" : "EDGE_TARGET_TYPE_UNKNOWN";
        JsonNode values = edge.get(key);
        if (!JsonValues.isArray(values) || values.size() == 0) {
            report.error(code, key + " 必须是非空数组", path + "." + key);
            return;
        }
        List<JsonNode> nodeTypes = arrayItems(template.get("node_types"));
        for (int index = 0; index < values.size(); index += 1) {
            JsonNode value = values.get(index);
            String text = JsonValues.asText(value);
            boolean known = nodeTypes.stream()
                    .anyMatch(node -> JsonValues.isObject(node) && text.equals(JsonValues.asText(node.get("type"))));
            if (!JsonValues.text(value) || !known) {
                report.error(unknownCode, "关系端点引用了未知节点类型", path + "." + key + "[" + index + "]");
            }
        }
    }

    // ── 字段定义校验 ──

    private static void validateFields(ValidationReport report, JsonNode fields, String path) {
        if (!JsonValues.isArray(fields)) {
            report.error("FIELDS_INVALID", "fields 必须是数组", path);
            return;
        }
        Set<String> keys = new HashSet<>();
        Set<String> ids = new HashSet<>();
        int primaryLabels = 0;
        List<JsonNode> items = arrayItems(fields);
        for (int index = 0; index < items.size(); index += 1) {
            String fieldPath = path + "[" + index + "]";
            JsonNode field = items.get(index);
            if (!JsonValues.isObject(field)) {
                report.error("FIELD_INVALID", "字段必须是对象且数组不能有空洞", fieldPath);
                continue;
            }
            for (String key : fieldNames(field)) {
                if (!FIELD_KEYS.contains(key)) {
                    report.error("FIELD_SCHEMA_PROPERTY_UNKNOWN", "字段定义包含未知属性：" + key, fieldPath + "." + key);
                }
            }
            String key = JsonValues.asText(field.get("key"));
            if (!JsonValues.text(field.get("key"))) {
                report.error("FIELD_KEY_REQUIRED", "字段 key 为必填项", fieldPath + ".key");
            } else if (keys.contains(key)) {
                report.error("FIELD_KEY_DUPLICATE", "字段 key 重复：" + key, fieldPath + ".key");
            } else {
                keys.add(key);
            }
            requireText(report, field, "label", "FIELD_LABEL_REQUIRED", fieldPath + ".label");

            boolean modern = JsonValues.has(field, "data_type");
            String fieldId = JsonValues.asText(field.get("field_id"));
            if (modern && fieldId.trim().isEmpty()) {
                report.error("FIELD_ID_REQUIRED", "新字段 field_id 为必填项", fieldPath + ".field_id");
            } else if (!fieldId.trim().isEmpty()) {
                if (ids.contains(fieldId)) {
                    report.error("FIELD_ID_DUPLICATE", "字段 field_id 重复：" + fieldId, fieldPath + ".field_id");
                } else {
                    ids.add(fieldId);
                }
            }
            if (modern && JsonValues.has(field, "type") && !field.get("data_type").equals(field.get("type"))) {
                report.error("FIELD_DATA_TYPE_CONFLICT", "data_type 与兼容 type 不一致", fieldPath + ".data_type");
            }
            String dataType = fieldTypeText(field);
            if (!FIELD_TYPES.contains(dataType)) {
                report.error("FIELD_TYPE_INVALID", "字段类型无效", fieldPath + (modern ? ".data_type" : ".type"));
            }
            if (!JsonValues.isBoolean(field.get("required"))) {
                report.error("FIELD_REQUIRED_INVALID", "required 必须是布尔值", fieldPath + ".required");
            }
            if (!JsonValues.has(field, "default")) {
                report.error("FIELD_DEFAULT_REQUIRED", "default 为必填项", fieldPath + ".default");
            }
            validateOptions(report, field, dataType, fieldPath);
            validateConstraints(report, field, fieldPath);
            validateSemantics(report, field, fieldPath);
            if (JsonValues.has(field, "default") && !JsonValues.isMissing(field.get("default"))
                    && !rawValueValid(field, field.get("default"))) {
                report.error("FIELD_DEFAULT_INVALID", "字段默认值不符合类型或约束", fieldPath + ".default");
            }
            if (JsonValues.has(field, "status")) {
                String status = JsonValues.asText(field.get("status"));
                if (!"active".equals(status) && !"archived".equals(status)) {
                    report.error("FIELD_STATUS_INVALID", "status 必须是 active 或 archived", fieldPath + ".status");
                }
            }
            if (JsonValues.has(field, "order") && !JsonValues.isFiniteNumber(field.get("order"))) {
                report.error("FIELD_ORDER_INVALID", "order 必须是有限数字", fieldPath + ".order");
            }
            JsonNode semantics = field.get("semantics");
            if (!"archived".equals(JsonValues.asText(field.get("status")))
                    && JsonValues.isObject(semantics) && JsonValues.booleanValue(semantics.get("primary_label"))) {
                primaryLabels += 1;
            }
        }
        if (primaryLabels > 1) {
            report.error("PRIMARY_LABEL_DUPLICATE", "同一元素类型最多一个主标签字段", path);
        }
    }

    private static void validateOptions(ValidationReport report, JsonNode field, String dataType, String path) {
        JsonNode options = field.get("options");
        if (JsonValues.has(field, "options") && !JsonValues.isArray(options)) {
            report.error("enum".equals(dataType) || "multi_enum".equals(dataType)
                            ? "ENUM_OPTIONS_INVALID" : "FIELD_OPTIONS_INVALID",
                    "字段 options 必须是非稀疏数组", path + ".options");
            return;
        }
        if (!"enum".equals(dataType) && !"multi_enum".equals(dataType)) {
            return;
        }
        if (!JsonValues.isArray(options) || options.size() == 0) {
            report.error("ENUM_OPTIONS_INVALID", "枚举字段必须包含非空 options", path + ".options");
            return;
        }
        Set<String> seen = new HashSet<>();
        for (int index = 0; index < options.size(); index += 1) {
            JsonNode option = options.get(index);
            String text = JsonValues.asText(option);
            if (!JsonValues.text(option) || seen.contains(text)) {
                report.error("ENUM_OPTIONS_INVALID", "枚举选项必须是非空且不重复的字符串",
                        path + ".options[" + index + "]");
            } else {
                seen.add(text);
            }
        }
    }

    private static void validateConstraints(ValidationReport report, JsonNode field, String path) {
        if (!JsonValues.has(field, "constraints")) {
            return;
        }
        JsonNode constraints = field.get("constraints");
        if (!JsonValues.isObject(constraints)) {
            report.error("FIELD_CONSTRAINTS_INVALID", "constraints 必须是对象", path + ".constraints");
            return;
        }
        for (String key : fieldNames(constraints)) {
            if (!CONSTRAINT_KEYS.contains(key)) {
                report.error("FIELD_CONSTRAINTS_INVALID", "constraints 包含未知属性：" + key,
                        path + ".constraints." + key);
            }
        }
        if (JsonValues.has(constraints, "unique") && !JsonValues.isBoolean(constraints.get("unique"))) {
            report.error("FIELD_CONSTRAINTS_INVALID", "unique 必须是布尔值", path + ".constraints.unique");
        }
        for (String key : List.of("min", "max")) {
            JsonNode value = constraints.get(key);
            if (value != null && !value.isNull() && !JsonValues.isFiniteNumber(value)) {
                report.error("FIELD_CONSTRAINTS_INVALID", key + " 必须是有限数字或 null", path + ".constraints." + key);
            }
        }
        double min = JsonValues.doubleValue(constraints.get("min"), Double.NaN);
        double max = JsonValues.doubleValue(constraints.get("max"), Double.NaN);
        if (!Double.isNaN(min) && !Double.isNaN(max) && min > max) {
            report.error("FIELD_CONSTRAINTS_INVALID", "min 不能大于 max", path + ".constraints");
        }
        JsonNode pattern = constraints.get("pattern");
        if (pattern != null && !pattern.isNull() && !pattern.isTextual()) {
            report.error("FIELD_CONSTRAINTS_INVALID", "pattern 必须是字符串或 null", path + ".constraints.pattern");
        } else if (pattern != null && pattern.isTextual() && compile(pattern.textValue()) == null) {
            report.error("FIELD_PATTERN_INVALID", "pattern 不是有效的正则表达式", path + ".constraints.pattern");
        }
    }

    private static void validateSemantics(ValidationReport report, JsonNode field, String path) {
        if (!JsonValues.has(field, "semantics")) {
            return;
        }
        JsonNode semantics = field.get("semantics");
        if (!JsonValues.isObject(semantics)) {
            report.error("FIELD_SEMANTICS_INVALID", "semantics 必须是对象", path + ".semantics");
            return;
        }
        for (String key : fieldNames(semantics)) {
            if (!SEMANTIC_KEYS.contains(key)) {
                report.error("FIELD_SEMANTICS_INVALID", "semantics 包含未知属性：" + key, path + ".semantics." + key);
            }
        }
        for (String key : SEMANTIC_KEYS) {
            if (JsonValues.has(semantics, key) && !JsonValues.isBoolean(semantics.get(key))) {
                report.error("FIELD_SEMANTICS_INVALID", key + " 必须是布尔值", path + ".semantics." + key);
            }
        }
    }

    // ── 图校验 ──

    private static void validateGraphAgainstMaps(JsonNode template, JsonNode graph, ValidationReport report,
                                                 String basePath) {
        JsonNode rulesNode = JsonValues.isObject(template.get("validation_rules"))
                ? template.get("validation_rules") : Json.obj();
        if (!JsonValues.isObject(graph)) {
            report.error("GRAPH_INVALID", "图必须是对象", basePath);
            return;
        }
        JsonNode rawNodes = graph.get("nodes");
        JsonNode rawEdges = graph.get("edges");
        if (!JsonValues.isArray(rawNodes)) {
            report.error("GRAPH_NODES_INVALID", "nodes 必须是数组", basePath + ".nodes");
        }
        if (!JsonValues.isArray(rawEdges)) {
            report.error("GRAPH_EDGES_INVALID", "edges 必须是数组", basePath + ".edges");
        }
        if (!JsonValues.isArray(rawNodes) || !JsonValues.isArray(rawEdges)) {
            return;
        }

        TypeMaps maps = typeMaps(template);
        Map<String, ElementRef> ids = new LinkedHashMap<>();
        Map<String, JsonNode> nodeById = new LinkedHashMap<>();
        Map<String, Map<String, String>> uniqueness = new HashMap<>();
        Set<String> sensitiveFields = new HashSet<>();

        List<JsonNode> nodes = arrayItems(rawNodes);
        for (int index = 0; index < nodes.size(); index += 1) {
            String path = basePath + ".nodes[" + index + "]";
            JsonNode node = nodes.get(index);
            if (!JsonValues.isObject(node)) {
                report.error("NODE_INVALID", "节点必须是对象且数组不能有空洞", path);
                continue;
            }
            String nodeId = JsonValues.asText(node.get("id"));
            if (!JsonValues.text(node.get("id"))) {
                report.error("NODE_ID_REQUIRED", "节点 ID 为必填项", path + ".id");
            } else {
                if (!isRuleDisabled(rulesNode, "unique_node_ids") && nodeById.containsKey(nodeId)) {
                    report.error("NODE_ID_DUPLICATE", "节点 ID 重复：" + nodeId, path + ".id");
                }
                ElementRef previous = ids.get(nodeId);
                if (previous != null) {
                    report.error("ELEMENT_ID_DUPLICATE", "元素 ID 重复：" + nodeId, path + ".id");
                } else {
                    ids.put(nodeId, new ElementRef("node", index));
                }
                nodeById.putIfAbsent(nodeId, node);
            }
            JsonNode definition = maps.nodes.get(JsonValues.asText(node.get("type")));
            if (definition == null) {
                report.error("NODE_TYPE_UNKNOWN", "未知节点类型", path + ".type");
                continue;
            }
            validateProperties(report, "node", JsonValues.asText(node.get("type")), definition,
                    node.get("properties"), path + ".properties", uniqueness, sensitiveFields);
            validateConditionalRequirements(report, template, node, path);
        }

        if ("intent-graph".equals(JsonValues.asText(template.get("template_id")))) {
            validateIntentGraphReferences(report, nodes, nodeById, basePath);
        }

        List<JsonNode> edges = arrayItems(rawEdges);
        for (int index = 0; index < edges.size(); index += 1) {
            String path = basePath + ".edges[" + index + "]";
            JsonNode edge = edges.get(index);
            if (!JsonValues.isObject(edge)) {
                report.error("EDGE_INVALID", "关系必须是对象且数组不能有空洞", path);
                continue;
            }
            String edgeId = JsonValues.asText(edge.get("id"));
            if (!JsonValues.text(edge.get("id"))) {
                report.error("EDGE_ID_REQUIRED", "关系 ID 为必填项", path + ".id");
            } else {
                ElementRef previous = ids.get(edgeId);
                if (!isRuleDisabled(rulesNode, "unique_edge_ids") && previous != null && "edge".equals(previous.kind)) {
                    report.error("EDGE_ID_DUPLICATE", "关系 ID 重复：" + edgeId, path + ".id");
                }
                if (previous != null) {
                    report.error("ELEMENT_ID_DUPLICATE", "元素 ID 重复：" + edgeId, path + ".id");
                } else {
                    ids.put(edgeId, new ElementRef("edge", index));
                }
            }
            String edgeType = JsonValues.asText(edge.get("type"));
            JsonNode definition = maps.edges.get(edgeType);
            if (definition == null) {
                report.error("EDGE_TYPE_UNKNOWN", "未知关系类型", path + ".type");
            }
            boolean hasSource = JsonValues.text(edge.get("source"));
            boolean hasTarget = JsonValues.text(edge.get("target"));
            if (!hasSource) {
                report.error("GRAPH_IMPORT_INVALID", "关系源节点必须是非空字符串", path + ".source");
            }
            if (!hasTarget) {
                report.error("GRAPH_IMPORT_INVALID", "关系目标节点必须是非空字符串", path + ".target");
            }
            String sourceId = JsonValues.asText(edge.get("source"));
            String targetId = JsonValues.asText(edge.get("target"));
            JsonNode source = hasSource ? nodeById.get(sourceId) : null;
            JsonNode target = hasTarget ? nodeById.get(targetId) : null;
            if (!isRuleDisabled(rulesNode, "no_orphan_edges") && hasSource && hasTarget
                    && (source == null || target == null)) {
                report.error("ORPHAN_EDGE", "关系端点不存在", path);
            }
            if (hasSource && hasTarget && sourceId.equals(targetId)
                    && !JsonValues.booleanValue(rulesNode.get("allow_self_loop"))) {
                report.error("SELF_LOOP_NOT_ALLOWED", "不允许自环关系", path);
            }
            if (definition != null) {
                if (source != null && !containsText(definition.get("source_types"),
                        JsonValues.asText(source.get("type")))) {
                    report.error("EDGE_ENDPOINT_TYPE_INVALID", "关系源节点类型不匹配", path + ".source");
                }
                if (target != null && !containsText(definition.get("target_types"),
                        JsonValues.asText(target.get("type")))) {
                    report.error("EDGE_ENDPOINT_TYPE_INVALID", "关系目标节点类型不匹配", path + ".target");
                }
                validateProperties(report, "edge", edgeType, definition, edge.get("properties"),
                        path + ".properties", uniqueness, sensitiveFields);
            }
        }

        JsonNode templateRef = graph.get("template_ref");
        if (JsonValues.isObject(templateRef)
                && (!JsonValues.asText(templateRef.get("template_id")).equals(JsonValues.asText(template.get("template_id")))
                || !JsonValues.asText(templateRef.get("template_version"))
                        .equals(JsonValues.asText(template.get("template_version"))))) {
            report.warn("TEMPLATE_VERSION_MISMATCH", "图文档模板引用与当前模板版本不一致", basePath + ".template_ref");
        }

        Set<String> connected = new HashSet<>();
        for (JsonNode edge : edges) {
            if (JsonValues.isObject(edge)) {
                connected.add(JsonValues.asText(edge.get("source")));
                connected.add(JsonValues.asText(edge.get("target")));
            }
        }
        for (int index = 0; index < nodes.size(); index += 1) {
            JsonNode node = nodes.get(index);
            String nodeId = JsonValues.asText(node.get("id"));
            if (JsonValues.isObject(node) && !nodeId.trim().isEmpty() && !connected.contains(nodeId)) {
                report.warn("ISOLATED_NODE", "节点没有任何关系：" + nodeId, basePath + ".nodes[" + index + "]");
            }
        }
    }

    /** 意图图谱专属引用完整性检查（answer_ref / 交付目标 / 槽位 / 输入映射）。 */
    private static void validateIntentGraphReferences(ValidationReport report, List<JsonNode> nodes,
                                                      Map<String, JsonNode> nodeById, String basePath) {
        for (int index = 0; index < nodes.size(); index += 1) {
            JsonNode node = nodes.get(index);
            JsonNode properties = node.get("properties");
            if (!JsonValues.isObject(node) || !"INTENT".equals(JsonValues.asText(node.get("type")))
                    || !JsonValues.isObject(properties)) {
                continue;
            }
            String nodePath = basePath + ".nodes[" + index + "].properties";
            String fulfillmentKind = JsonValues.asText(properties.get("fulfillment_kind"));
            JsonNode answerRef = properties.get("answer_ref");
            if ("answer".equals(fulfillmentKind) && JsonValues.isFilled(answerRef)) {
                JsonNode answer = nodeById.get(JsonValues.asText(answerRef));
                JsonNode answerProps = answer == null ? null : answer.get("properties");
                if (answer == null || !"KNOWLEDGE_ANSWER".equals(JsonValues.asText(answer.get("type")))) {
                    report.error("FULFILLMENT_REFERENCE_INVALID",
                            "知识答案引用必须指向当前图谱的 KNOWLEDGE_ANSWER 节点", nodePath + ".answer_ref");
                } else if (!JsonValues.isFilled(properties.get("answer_text"))
                        && (!JsonValues.isObject(answerProps) || !JsonValues.isFilled(answerProps.get("answer_text")))) {
                    report.error("ANSWER_CONTENT_REQUIRED",
                            "引用的知识答案缺少正文，且意图未配置直接回答", nodePath + ".answer_ref");
                } else if (JsonValues.isObject(answerProps)
                        && "mock".equals(JsonValues.asText(answerProps.get("content_status")))) {
                    report.warn("MOCK_ANSWER_CONTENT", "引用的知识答案仍为演示内容", nodePath + ".answer_ref");
                }
            }

            String targetField = FULFILLMENT_REF_FIELD.get(fulfillmentKind);
            JsonNode targetRef = targetField == null ? null : properties.get(targetField);
            if (targetRef != null && targetRef.isTextual()) {
                String value = targetRef.textValue();
                if (MOCK_REF.matcher(value).find() || MOCK_PATH.matcher(value).find()) {
                    report.warn("MOCK_FULFILLMENT_REFERENCE",
                            "交付目标仍为演示引用，运行前需替换为真实能力", nodePath + "." + targetField);
                }
            }

            JsonNode slotRefs = properties.get("required_slot_refs");
            if (JsonValues.isArray(slotRefs)) {
                for (int slotIndex = 0; slotIndex < slotRefs.size(); slotIndex += 1) {
                    JsonNode slot = nodeById.get(JsonValues.asText(slotRefs.get(slotIndex)));
                    if (slot == null || !"SLOT".equals(JsonValues.asText(slot.get("type")))) {
                        report.error("FULFILLMENT_REFERENCE_INVALID",
                                "必需槽位引用必须指向当前图谱的 SLOT 节点",
                                nodePath + ".required_slot_refs[" + slotIndex + "]");
                    }
                }
            }

            JsonNode mappingText = properties.get("input_mapping_json");
            if (MAPPING_FULFILLMENT_KINDS.contains(fulfillmentKind) && JsonValues.isFilled(mappingText)) {
                JsonNode mapping = null;
                try {
                    mapping = Json.read(mappingText.textValue());
                } catch (RuntimeException error) {
                    mapping = null;
                }
                boolean valid = JsonValues.isObject(mapping) && mappingValid((ObjectNode) mapping, nodeById);
                if (!valid) {
                    report.error("INPUT_MAPPING_INVALID",
                            "输入参数映射必须是“参数名 → 当前图谱 SLOT 节点 ID”的 JSON 对象",
                            nodePath + ".input_mapping_json");
                }
            }
        }
    }

    private static boolean mappingValid(ObjectNode mapping, Map<String, JsonNode> nodeById) {
        for (String key : fieldNames(mapping)) {
            JsonNode value = mapping.get(key);
            if (key.trim().isEmpty() || !JsonValues.text(value)) {
                return false;
            }
            JsonNode slot = nodeById.get(JsonValues.asText(value));
            if (slot == null || !"SLOT".equals(JsonValues.asText(slot.get("type")))) {
                return false;
            }
        }
        return true;
    }

    private static void validateProperties(ValidationReport report, String kind, String typeId, JsonNode definition,
                                           JsonNode properties, String path,
                                           Map<String, Map<String, String>> uniqueness,
                                           Set<String> sensitiveFields) {
        if (!JsonValues.isObject(properties)) {
            report.error("node".equals(kind) ? "NODE_PROPERTIES_INVALID" : "EDGE_PROPERTIES_INVALID",
                    ("node".equals(kind) ? "节点" : "关系") + " properties 必须是对象", path);
            return;
        }
        List<JsonNode> fields = arrayItems(definition.get("fields"));
        Map<String, FieldEntry> byKey = new LinkedHashMap<>();
        for (int index = 0; index < fields.size(); index += 1) {
            JsonNode field = fields.get(index);
            if (JsonValues.isObject(field) && JsonValues.text(field.get("key"))) {
                byKey.put(JsonValues.asText(field.get("key")), new FieldEntry(field, index));
            }
        }
        for (String key : fieldNames(properties)) {
            if (!byKey.containsKey(key)) {
                report.error("PROPERTY_NOT_IN_SCHEMA", "属性未在 Schema 中声明：" + key, path + "." + key);
            }
        }
        for (Map.Entry<String, FieldEntry> entry : byKey.entrySet()) {
            String key = entry.getKey();
            JsonNode field = entry.getValue().field();
            String valuePath = path + "." + key;
            JsonNode value = properties.get(key);
            boolean valid = validateValue(report, field, value, valuePath);
            String identity = fieldIdentity(kind, typeId, field, entry.getValue().index());
            String scope = kind + "\u0000" + typeId + "\u0000" + identity;
            JsonNode constraints = field.get("constraints");
            if (valid && !JsonValues.isMissing(value) && JsonValues.isObject(constraints)
                    && JsonValues.booleanValue(constraints.get("unique"))) {
                Map<String, String> seen = uniqueness.computeIfAbsent(scope, ignored -> new LinkedHashMap<>());
                String canonical = canonicalValue(value);
                if (seen.containsKey(canonical)) {
                    report.error("FIELD_UNIQUE_CONFLICT", "字段值违反唯一约束：" + key, valuePath);
                } else {
                    seen.put(canonical, valuePath);
                }
            }
            JsonNode semantics = field.get("semantics");
            if (JsonValues.isMeaningful(value) && JsonValues.isObject(semantics)
                    && JsonValues.booleanValue(semantics.get("sensitive")) && !sensitiveFields.contains(scope)) {
                sensitiveFields.add(scope);
                report.warn("SENSITIVE_FIELD_PRESENT", "图中包含敏感字段值：" + key, valuePath);
            }
        }
        JsonNode primary = primaryField(definition);
        if (primary != null && !JsonValues.booleanValue(primary.get("required"))
                && JsonValues.isMissing(properties.get(JsonValues.asText(primary.get("key"))))) {
            report.warn("OPTIONAL_PRIMARY_LABEL_EMPTY",
                    "可选主标签为空：" + JsonValues.asText(primary.get("key")),
                    path + "." + JsonValues.asText(primary.get("key")));
        }
    }

    private static void validateConditionalRequirements(ValidationReport report, JsonNode template, JsonNode node,
                                                        String path) {
        JsonNode metadata = template.get("metadata");
        JsonNode requirements = JsonValues.isObject(metadata) ? metadata.get("conditional_requirements") : null;
        if (!JsonValues.isArray(requirements)) {
            return;
        }
        JsonNode properties = node.get("properties");
        if (!JsonValues.isObject(properties)) {
            return;
        }
        String nodeType = JsonValues.asText(node.get("type"));
        for (JsonNode raw : requirements) {
            if (!JsonValues.isObject(raw) || !nodeType.equals(JsonValues.asText(raw.get("node_type")))) {
                continue;
            }
            String whenField = JsonValues.asText(raw.get("when_field"));
            JsonNode whenValue = raw.get("when_value");
            if (!sameValue(properties.get(whenField), whenValue)) {
                continue;
            }
            for (String key : textKeys(raw.get("all_of"))) {
                if (!JsonValues.isFilled(properties.get(key))) {
                    report.error("CONDITIONAL_FIELD_REQUIRED",
                            "交付方式 " + JsonValues.asText(whenValue) + " 缺少必填配置：" + key,
                            path + ".properties." + key);
                }
            }
            List<String> anyOf = textKeys(raw.get("any_of"));
            if (!anyOf.isEmpty() && anyOf.stream().noneMatch(key -> JsonValues.isFilled(properties.get(key)))) {
                report.error("CONDITIONAL_ANY_REQUIRED",
                        "交付方式 " + JsonValues.asText(whenValue) + " 至少需要配置：" + String.join(" 或 ", anyOf),
                        path + ".properties");
            }
        }
    }

    // ── 值级校验 ──

    private static boolean validateValue(ValidationReport report, JsonNode field, JsonNode value, String path) {
        if (JsonValues.isMissing(value)) {
            if (!"archived".equals(JsonValues.asText(field.get("status")))
                    && JsonValues.booleanValue(field.get("required"))) {
                report.error("FIELD_REQUIRED", "必填字段缺失：" + JsonValues.asText(field.get("key")), path);
            }
            return false;
        }
        String dataType = fieldTypeText(field);
        String key = JsonValues.asText(field.get("key"));
        switch (dataType) {
            case "string", "multiline" -> {
                if (!value.isTextual()) {
                    report.error("FIELD_TYPE_INVALID", "字段值类型无效：" + key, path);
                    return false;
                }
                FieldPattern expression = fieldPattern(field);
                if (expression.invalid() || (expression.pattern() != null
                        && !expression.pattern().matcher(value.textValue()).find())) {
                    report.error("FIELD_PATTERN_INVALID", "字段值不符合格式：" + key, path);
                    return false;
                }
                return true;
            }
            case "number" -> {
                if (!JsonValues.isFiniteNumber(value)) {
                    report.error("FIELD_TYPE_INVALID", "字段值类型无效：" + key, path);
                    return false;
                }
                JsonNode constraints = JsonValues.isObject(field.get("constraints")) ? field.get("constraints") : Json.obj();
                double number = value.doubleValue();
                double min = JsonValues.doubleValue(constraints.get("min"), Double.NaN);
                double max = JsonValues.doubleValue(constraints.get("max"), Double.NaN);
                if ((!Double.isNaN(min) && number < min) || (!Double.isNaN(max) && number > max)) {
                    report.error("FIELD_RANGE_INVALID", "字段值超出范围：" + key, path);
                    return false;
                }
                return true;
            }
            case "boolean" -> {
                if (!value.isBoolean()) {
                    report.error("FIELD_TYPE_INVALID", "字段值类型无效：" + key, path);
                    return false;
                }
                return true;
            }
            case "date" -> {
                if (!JsonValues.strictDate(value)) {
                    report.error("FIELD_TYPE_INVALID", "字段值类型无效：" + key, path);
                    return false;
                }
                return true;
            }
            case "enum" -> {
                if (!containsNode(field.get("options"), value)) {
                    report.error("ENUM_VALUE_INVALID", "枚举字段值无效：" + key, path);
                    return false;
                }
                return true;
            }
            case "multi_enum", "tags" -> {
                if (!validArrayForType(field, value, dataType)) {
                    report.error("FIELD_ARRAY_INVALID", "数组字段值无效：" + key, path);
                    return false;
                }
                return true;
            }
            case "scenes_array" -> {
                if (!value.isTextual() && !value.isArray()) {
                    report.error("FIELD_TYPE_INVALID", "字段值类型无效：" + key, path);
                    return false;
                }
                return true;
            }
            case "url" -> {
                if (!JsonValues.validUrl(value)) {
                    report.error("FIELD_URL_INVALID", "URL 字段值无效：" + key, path);
                    return false;
                }
                return true;
            }
            default -> {
                report.error("FIELD_TYPE_INVALID", "字段值类型无效：" + key, path);
                return false;
            }
        }
    }

    /** 只判定合法性、不产出错误，用于 default 值自检（对应 rawValueValid）。 */
    private static boolean rawValueValid(JsonNode field, JsonNode value) {
        if (JsonValues.isMissing(value)) {
            return true;
        }
        String dataType = fieldTypeText(field);
        switch (dataType) {
            case "string", "multiline" -> {
                if (!value.isTextual()) {
                    return false;
                }
                FieldPattern expression = fieldPattern(field);
                return !expression.invalid()
                        && (expression.pattern() == null || expression.pattern().matcher(value.textValue()).find());
            }
            case "number" -> {
                if (!JsonValues.isFiniteNumber(value)) {
                    return false;
                }
                JsonNode constraints = JsonValues.isObject(field.get("constraints"))
                        ? field.get("constraints") : Json.obj();
                double number = value.doubleValue();
                double min = JsonValues.doubleValue(constraints.get("min"), Double.NaN);
                double max = JsonValues.doubleValue(constraints.get("max"), Double.NaN);
                return !(!Double.isNaN(min) && number < min) && !(!Double.isNaN(max) && number > max);
            }
            case "boolean" -> {
                return value.isBoolean();
            }
            case "date" -> {
                return JsonValues.strictDate(value);
            }
            case "enum" -> {
                return containsNode(field.get("options"), value);
            }
            case "multi_enum", "tags" -> {
                return validArrayForType(field, value, dataType);
            }
            case "scenes_array" -> {
                return value.isTextual() || value.isArray();
            }
            case "url" -> {
                return JsonValues.validUrl(value);
            }
            default -> {
                return false;
            }
        }
    }

    private static boolean validArrayForType(JsonNode field, JsonNode value, String dataType) {
        if (!JsonValues.isArray(value)) {
            return false;
        }
        if ("tags".equals(dataType)) {
            return JsonValues.isTextArray(value);
        }
        for (JsonNode item : value) {
            if (!JsonValues.text(item) || !containsNode(field.get("options"), item)) {
                return false;
            }
        }
        return true;
    }

    // ── 模板消费描述（describeConsumption） ──

    public static ObjectNode describeConsumption(JsonNode template) {
        ValidationReport validation = validateTemplate(template);
        if (!validation.valid()) {
            throw new GraphBuilderException("TEMPLATE_VALIDATION_FAILED", "模板校验失败")
                    .withValidation(Json.mapper().valueToTree(validation));
        }
        ObjectNode aggregate = Json.obj();
        aggregate.put("type_count", template.path("node_types").size() + template.path("edge_types").size());
        aggregate.put("active_field_count", 0);
        aggregate.put("primary_label_count", 0);
        aggregate.put("searchable_count", 0);
        aggregate.put("filterable_count", 0);
        aggregate.put("unique_count", 0);
        aggregate.put("sensitive_count", 0);

        ObjectNode result = Json.obj();
        result.set("node_types", describeTypes(arrayItems(template.get("node_types")), "node", aggregate));
        result.set("edge_types", describeTypes(arrayItems(template.get("edge_types")), "edge", aggregate));
        result.set("aggregate", aggregate);
        return result;
    }

    private static com.fasterxml.jackson.databind.node.ArrayNode describeTypes(List<JsonNode> definitions, String kind,
                                                                              ObjectNode aggregate) {
        com.fasterxml.jackson.databind.node.ArrayNode output = Json.arr();
        for (JsonNode definition : definitions) {
            ObjectNode descriptor = Json.obj();
            descriptor.put("type", JsonValues.asText(definition.get("type")));
            descriptor.put("label", JsonValues.asText(definition.get("label")));
            descriptor.put("element_kind", kind);
            descriptor.putNull("primary_label");
            descriptor.set("searchable", Json.arr());
            descriptor.set("filterable", Json.arr());
            descriptor.set("unique", Json.arr());
            descriptor.set("sensitive", Json.arr());

            List<JsonNode> fields = arrayItems(definition.get("fields"));
            for (int index = 0; index < fields.size(); index += 1) {
                JsonNode field = fields.get(index);
                if ("archived".equals(JsonValues.asText(field.get("status")))) {
                    continue;
                }
                ObjectNode summary = describeField(kind, JsonValues.asText(definition.get("type")), field, index);
                aggregate.put("active_field_count", aggregate.get("active_field_count").intValue() + 1);
                JsonNode semantics = field.get("semantics");
                JsonNode constraints = field.get("constraints");
                if (JsonValues.isObject(semantics) && JsonValues.booleanValue(semantics.get("primary_label"))) {
                    descriptor.set("primary_label", summary);
                }
                if (JsonValues.isObject(semantics) && JsonValues.booleanValue(semantics.get("searchable"))) {
                    ((com.fasterxml.jackson.databind.node.ArrayNode) descriptor.get("searchable")).add(summary);
                    aggregate.put("searchable_count", aggregate.get("searchable_count").intValue() + 1);
                }
                if (JsonValues.isObject(semantics) && JsonValues.booleanValue(semantics.get("filterable"))) {
                    ((com.fasterxml.jackson.databind.node.ArrayNode) descriptor.get("filterable")).add(summary);
                    aggregate.put("filterable_count", aggregate.get("filterable_count").intValue() + 1);
                }
                if (JsonValues.isObject(constraints) && JsonValues.booleanValue(constraints.get("unique"))) {
                    ((com.fasterxml.jackson.databind.node.ArrayNode) descriptor.get("unique")).add(summary);
                    aggregate.put("unique_count", aggregate.get("unique_count").intValue() + 1);
                }
                if (JsonValues.isObject(semantics) && JsonValues.booleanValue(semantics.get("sensitive"))) {
                    ((com.fasterxml.jackson.databind.node.ArrayNode) descriptor.get("sensitive")).add(summary);
                    aggregate.put("sensitive_count", aggregate.get("sensitive_count").intValue() + 1);
                }
            }
            if (!descriptor.get("primary_label").isNull()) {
                aggregate.put("primary_label_count", aggregate.get("primary_label_count").intValue() + 1);
            }
            output.add(descriptor);
        }
        return output;
    }

    private static ObjectNode describeField(String kind, String typeId, JsonNode field, int index) {
        ObjectNode summary = Json.obj();
        summary.put("field_id", fieldIdentity(kind, typeId, field, index));
        summary.put("key", JsonValues.asText(field.get("key")));
        summary.put("label", JsonValues.asText(field.get("label")));
        summary.put("data_type", fieldTypeText(field));
        return summary;
    }

    // ── 内部工具 ──

    private record ElementRef(String kind, int index) {
    }

    private record FieldEntry(JsonNode field, int index) {
    }

    private record FieldPattern(Pattern pattern, boolean invalid) {
        static final FieldPattern ABSENT = new FieldPattern(null, false);
        static final FieldPattern INVALID = new FieldPattern(null, true);
    }

    private record TypeMaps(Map<String, JsonNode> nodes, Map<String, JsonNode> edges) {
    }

    private static TypeMaps typeMaps(JsonNode template) {
        Map<String, JsonNode> nodes = new LinkedHashMap<>();
        Map<String, JsonNode> edges = new LinkedHashMap<>();
        for (JsonNode node : arrayItems(template == null ? null : template.get("node_types"))) {
            if (JsonValues.isObject(node) && JsonValues.text(node.get("type"))) {
                nodes.put(JsonValues.asText(node.get("type")), node);
            }
        }
        for (JsonNode edge : arrayItems(template == null ? null : template.get("edge_types"))) {
            if (JsonValues.isObject(edge) && JsonValues.text(edge.get("type"))) {
                edges.put(JsonValues.asText(edge.get("type")), edge);
            }
        }
        return new TypeMaps(nodes, edges);
    }

    private static JsonNode findNodeType(List<JsonNode> nodeTypes, String type) {
        return nodeTypes.stream()
                .filter(node -> JsonValues.isObject(node) && type.equals(JsonValues.asText(node.get("type"))))
                .findFirst()
                .orElse(null);
    }

    private static JsonNode findFieldByKey(List<JsonNode> fields, String key) {
        return fields.stream()
                .filter(field -> key.equals(JsonValues.asText(field.get("key"))))
                .findFirst()
                .orElse(null);
    }

    private static String fieldTypeText(JsonNode field) {
        if (field == null) {
            return "";
        }
        JsonNode dataType = JsonValues.has(field, "data_type") ? field.get("data_type") : field.get("type");
        return JsonValues.asText(dataType);
    }

    private static String fieldIdentity(String kind, String typeId, JsonNode field, int index) {
        String fieldId = JsonValues.asText(field.get("field_id"));
        if (!fieldId.trim().isEmpty()) {
            return fieldId;
        }
        String key = JsonValues.asText(field.get("key"));
        return "legacy:" + kind + ":" + typeId + ":" + (key.trim().isEmpty() ? String.valueOf(index) : key);
    }

    private static FieldPattern fieldPattern(JsonNode field) {
        JsonNode constraints = field.get("constraints");
        if (!JsonValues.isObject(constraints)) {
            return FieldPattern.ABSENT;
        }
        JsonNode pattern = constraints.get("pattern");
        if (pattern == null || pattern.isNull() || (pattern.isTextual() && pattern.textValue().isEmpty())) {
            return FieldPattern.ABSENT;
        }
        if (!pattern.isTextual()) {
            return FieldPattern.INVALID;
        }
        Pattern compiled = compile(pattern.textValue());
        return compiled == null ? FieldPattern.INVALID : new FieldPattern(compiled, false);
    }

    /** Node: {@code try { new RegExp(p) } catch (error) { return false }}——非法正则按 INVALID 处理。 */
    private static Pattern compile(String expression) {
        try {
            return Pattern.compile(expression);
        } catch (IllegalArgumentException error) {
            // PatternSyntaxException 是 IllegalArgumentException 的子类，一并覆盖
            return null;
        }
    }

    /** JS: {@code Array.isArray(v) ? 'array:'+JSON.stringify(v) : typeof v + ':' + String(v)} */
    private static String canonicalValue(JsonNode value) {
        if (JsonValues.isArray(value)) {
            return "array:" + Json.write(value);
        }
        return jsTypeOf(value) + ":" + jsStringOf(value);
    }

    private static String jsTypeOf(JsonNode value) {
        if (value == null || value.isMissingNode()) {
            return "undefined";
        }
        if (value.isTextual()) {
            return "string";
        }
        if (value.isNumber()) {
            return "number";
        }
        if (value.isBoolean()) {
            return "boolean";
        }
        return "object";
    }

    private static String jsStringOf(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return "null";
        }
        if (value.isTextual()) {
            return value.textValue();
        }
        if (value.isDouble() || value.isFloat()) {
            double number = value.doubleValue();
            if (number == Math.rint(number) && !Double.isInfinite(number)) {
                return String.valueOf((long) number);
            }
            return String.valueOf(number);
        }
        if (value.isObject()) {
            return "[object Object]";
        }
        return value.asText();
    }

    private static JsonNode primaryField(JsonNode definition) {
        List<JsonNode> fields = arrayItems(definition.get("fields"));
        boolean hasSemantics = false;
        for (JsonNode field : fields) {
            if (!JsonValues.isObject(field) || "archived".equals(JsonValues.asText(field.get("status")))) {
                continue;
            }
            if (JsonValues.has(field, "semantics")) {
                hasSemantics = true;
            }
            JsonNode semantics = field.get("semantics");
            if (JsonValues.isObject(semantics) && JsonValues.booleanValue(semantics.get("primary_label"))) {
                return field;
            }
        }
        if (hasSemantics) {
            return null;
        }
        for (JsonNode field : fields) {
            if (JsonValues.isObject(field) && !"archived".equals(JsonValues.asText(field.get("status")))) {
                String dataType = fieldTypeText(field);
                if ("string".equals(dataType) || "multiline".equals(dataType)) {
                    return field;
                }
            }
        }
        return null;
    }

    private static void requireText(ValidationReport report, JsonNode object, String key, String code, String path) {
        if (!JsonValues.isObject(object) || !JsonValues.text(object.get(key))) {
            report.error(code, key + " 为必填项", path);
        }
    }

    /** {@code rules[key] !== false} —— 未声明时按开启处理。 */
    private static boolean isRuleDisabled(JsonNode rules, String key) {
        JsonNode value = rules.get(key);
        return value != null && value.isBoolean() && !value.booleanValue();
    }

    private static boolean containsText(JsonNode array, String value) {
        if (!JsonValues.isArray(array)) {
            return false;
        }
        for (JsonNode item : array) {
            if (JsonValues.asText(item).equals(value)) {
                return true;
            }
        }
        return false;
    }

    /** 对应 JS 的 {@code options.includes(value)}：严格相等比较。 */
    private static boolean containsNode(JsonNode array, JsonNode value) {
        if (!JsonValues.isArray(array) || value == null) {
            return false;
        }
        for (JsonNode item : array) {
            if (sameValue(item, value)) {
                return true;
            }
        }
        return false;
    }

    /**
     * JS 的 {@code ===} 在数字上不区分整型与浮点（{@code 1 === 1.0}）。
     * Jackson 的 {@code IntNode.equals(DoubleNode)} 为 false，故数字单独按数值比较。
     */
    private static boolean sameValue(JsonNode left, JsonNode right) {
        if (left == null || right == null) {
            return left == right;
        }
        if (left.isNumber() && right.isNumber()) {
            return left.doubleValue() == right.doubleValue();
        }
        return left.equals(right);
    }

    private static List<JsonNode> arrayItems(JsonNode array) {
        List<JsonNode> items = new ArrayList<>();
        if (JsonValues.isArray(array)) {
            array.forEach(items::add);
        }
        return items;
    }

    private static List<String> textKeys(JsonNode array) {
        List<String> keys = new ArrayList<>();
        if (JsonValues.isArray(array)) {
            for (JsonNode item : array) {
                keys.add(JsonValues.asText(item));
            }
        }
        return keys;
    }

    private static List<String> fieldNames(JsonNode object) {
        List<String> names = new ArrayList<>();
        if (JsonValues.isObject(object)) {
            object.fieldNames().forEachRemaining(names::add);
        }
        return names;
    }
}

package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.llm.LlmClient;
import com.graphbuilder.core.source.SourceModel;
import com.graphbuilder.core.text.JsCollations;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * LLM 语义质检引擎（源表层），移植自 {@code tools/quality-semantic.js}。
 *
 * <p>承接注册表中 {@code engine = llm / mixed} 的语义部分：
 * <pre>
 * R01 描述与别名/词组语义不一致
 * R02 负例与别名语义等价（与确定性重复合并去重）
 * R03 描述跨功能语义高度相似
 * R04 别名跨功能语义高度相似
 * </pre>
 *
 * <p>约束（与 Node 侧一致）：全部 warning，不参与发布门禁阻断；随 {@code /quality/scan}
 * 自动执行，结果按「规则 + 输入 digest + prompt 版本」落盘缓存；单条规则失败不影响确定性
 * 规则结果，只回传状态；跨功能语义判定先做「同父兄弟」粗筛，避免 O(n²) 送模型。
 *
 * <p>digest 是这套机制的枢纽：它由 {@link #PROMPT_VERSION} + ruleId + 判定项数组的
 * <b>紧凑且保序</b>的 JSON 串算 sha1。因此这里必须走 {@link Json#write}，
 * 不能用 {@link Json#canonicalize}——后者会递归排序对象键，算出的是另一个摘要，
 * 与 Node 版落在同一个 {@code quality/llm-cache/} 目录里就会互相认不出来。
 *
 * <p>刻意不实现 Node 的模块级 {@code inFlight} 跨请求去重（同一 digest 并发只发一次模型请求）：
 * 它依赖单进程事件循环，Java 侧要做对得上等价语义需要跨副本的分布式锁，收益不抵复杂度。
 * 同一请求内四条规则各自独立，不存在重复调用。
 */
public final class QualitySemantic {

    public static final String PROMPT_VERSION = "v4";
    public static final int MAX_ITEMS_PER_RULE = 120;
    public static final int MAX_PAIRS = 60;
    public static final int CACHE_KEEP_PER_RULE = 100;
    public static final int TEXT_LIMIT = 160;

    public static final String SYSTEM = "你是银行手机银行意图图谱质检专家。输出严格 JSON，不输出任何解释。";

    /** 注册表里 {@code engine} 为 llm / mixed 的规则，顺序即 {@code rules} 未排序前的顺序。 */
    public static final List<String> SEMANTIC_RULE_IDS;

    private static final Map<String, String> PROMPTS = new LinkedHashMap<>();

    /** 模型常把 JSON 裹在 markdown 代码块里，先剥壳再解析。 */
    private static final Pattern FENCED_JSON =
            Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);

    /**
     * 四条规则并发执行（Node 侧是 {@code Promise.all}）。串行会把最坏耗时放大到四倍——
     * 单次调用超时上限就有 5 分钟。池是共享的 daemon 线程，首次使用时才创建，
     * 不阻塞 JVM 退出，也不需要在宿主平台里显式关闭。
     */
    private static final ExecutorService POOL = Executors.newFixedThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "quality-semantic");
        thread.setDaemon(true);
        return thread;
    });

    static {
        List<String> ids = new ArrayList<>();
        for (QualityRule rule : QualityRules.RULES) {
            if ("llm".equals(rule.engine()) || "mixed".equals(rule.engine())) {
                ids.add(rule.id());
            }
        }
        SEMANTIC_RULE_IDS = List.copyOf(ids);

        PROMPTS.put("R01", String.join("\n",
                "逐条判断功能描述（description）与同一功能的别名/关键词/词组是否语义明显冲突。",
                "只报告明显冲突（例如描述是查余额、别名却全是转账），不报告措辞差异、覆盖不全、数量多少。",
                "reason 只描述冲突本身，不要包含功能ID或功能名称（系统会自动标注目标功能）。",
                "输出：{\"issues\":[{\"index\":序号,\"reason\":\"冲突原因\",\"suggestion\":\"统一口径的建议\"}]}；"
                        + "没有问题输出 {\"issues\":[]}。"));
        PROMPTS.put("R02", String.join("\n",
                "逐条判断负例（negatives）中哪些与该功能别名（aliases）语义等价（例如「查余额」与「余额查询」）。",
                "只报告语义等价或几乎等价的项，不报告相关但不同的说法；完全相同项已由确定性规则处理，这里只补语义等价。",
                "reason 只描述冲突本身，不要包含功能ID或功能名称（系统会自动标注目标功能）。",
                "输出：{\"issues\":[{\"index\":序号,\"conflicts\":[{\"negative\":\"负例原文\",\"alias\":\"别名原文\","
                        + "\"reason\":\"为何等价\"}],\"suggestion\":\"建议保留哪一侧\"}]}；没有问题输出 {\"issues\":[]}。"));
        PROMPTS.put("R03", String.join("\n",
                "下面每一对银行手机APP功能，判断两者的描述（description）是否语义高度相似或指向同一用户目标"
                        + "（用户无法据此区分）。",
                "只报告明显相似或同一目标的情况，不报告同属一个业务域的泛泛相似。",
                "reason 只描述冲突本身，不要重复功能ID或功能名称（系统会自动标注这一对功能）。",
                "输出：{\"issues\":[{\"index\":序号,\"conflict\":true,\"reason\":\"相似原因\","
                        + "\"suggestion\":\"如何区分或合并\"}]}；没有问题输出 {\"issues\":[]}。"));
        PROMPTS.put("R04", String.join("\n",
                "下面每一对银行手机APP功能，判断两者的别名（aliases）是否语义高度相似"
                        + "（同一句用户问法可能被两者同时响应）。",
                "只报告语义高度相似的别名对，不报告同义词库级别的泛化关系。",
                "reason 只描述冲突本身，不要重复功能ID或功能名称（系统会自动标注这一对功能）。",
                "输出：{\"issues\":[{\"index\":序号,\"conflict\":true,\"reason\":\"相似原因\","
                        + "\"suggestion\":\"归属建议\"}]}；没有问题输出 {\"issues\":[]}。"));
    }

    private QualitySemantic() {
    }

    // ── 注入点 ──

    /**
     * 模型调用注入点，对应 Node 的 {@code options.callLLM(ruleId, prompt, system)}。
     *
     * <p>Node 侧允许它直接返回已解析的对象，Java 侧收敛为「只返回文本」：真实网关返回的就是文本，
     * 测试里的假实现同样返回文本，这样解析路径（{@link #parseJsonLoose}）永远被覆盖到。
     */
    public interface LlmCall {

        String call(String ruleId, String prompt, String system);
    }

    /**
     * @param storageDir 资产存储目录（{@code quality/llm-cache/} 的父级），null 时按当前目录处理
     * @param callLlm    显式注入的模型调用，优先于 {@code llmClient}
     * @param llmClient  默认模型客户端，{@code null} 或无路由时该规则降级为 {@code skipped}
     */
    public record Options(Path storageDir, LlmCall callLlm, LlmClient llmClient) {

        public Options(Path storageDir, LlmClient llmClient) {
            this(storageDir, null, llmClient);
        }
    }

    /** 单条规则的执行结果。{@code findings} 不进入 {@link #toJson()}（Node 侧同样只在内部传递）。 */
    public record RuleOutcome(String ruleId, String status, int count, String digest, boolean truncated,
                              String error, List<QualityFinding> findings) {

        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            node.put("ruleId", ruleId);
            node.put("status", status);
            node.put("count", count);
            node.put("digest", digest);
            node.put("truncated", truncated);
            if (error == null) {
                node.putNull("error");
            } else {
                node.put("error", error);
            }
            return node;
        }
    }

    /** 全部语义规则的执行结果，键序与 Node 的 {@code run()} 返回值一致。 */
    public record Result(List<QualityFinding> findings, List<RuleOutcome> rules,
                         boolean llmAvailable, String promptVersion) {

        public ObjectNode toJson() {
            ObjectNode node = Json.obj();
            ArrayNode findingArray = Json.arr();
            findings.forEach(finding -> findingArray.add(finding.toJson()));
            node.set("findings", findingArray);
            node.set("rules", rulesJson());
            node.put("llmAvailable", llmAvailable);
            node.put("promptVersion", promptVersion);
            return node;
        }

        public ArrayNode rulesJson() {
            ArrayNode array = Json.arr();
            rules.forEach(rule -> array.add(rule.toJson()));
            return array;
        }
    }

    // ── 判定项采集 ──

    /**
     * 采集判定项。{@code index} 为送入模型的稳定序号，用于把模型结论映射回具体目标。
     *
     * <p>每个判定项的键序是 digest 的一部分，改一个键名或换一个顺序都会让既有缓存全部失效，
     * 因此这里严格按 Node 的写入顺序 {@code put}。
     */
    public static List<ObjectNode> collectItems(JsonNode model, String ruleId) {
        List<JsonNode> rows = modelRows(model);
        if (rows.isEmpty()) {
            return List.of();
        }
        List<ObjectNode> items = new ArrayList<>();
        if ("R01".equals(ruleId)) {
            for (JsonNode row : rows) {
                if (text(row.get("description")).isEmpty()) {
                    continue;
                }
                ObjectNode item = Json.obj();
                item.put("funcId", text(row.get("funcId")));
                item.set("rowNumber", rawOrNull(row.get("rowNumber")));
                item.put("name", text(row.get("name")));
                item.put("description", clip(row.get("description")));
                item.set("aliases", listOf(row.get("aliases")));
                item.set("keywords", listOf(row.get("keywords")));
                item.set("termSets", listOf(row.get("termSets")));
                items.add(item);
            }
        } else if ("R02".equals(ruleId)) {
            for (JsonNode row : rows) {
                ArrayNode aliases = listOf(row.get("aliases"));
                ArrayNode negatives = listOf(row.get("negatives"));
                if (aliases.isEmpty() || negatives.isEmpty()) {
                    continue;
                }
                ObjectNode item = Json.obj();
                item.put("funcId", text(row.get("funcId")));
                item.set("rowNumber", rawOrNull(row.get("rowNumber")));
                item.put("name", text(row.get("name")));
                item.set("aliases", aliases);
                item.set("negatives", negatives);
                items.add(item);
            }
        } else if ("R03".equals(ruleId) || "R04".equals(ruleId)) {
            for (JsonNode[] pair : siblingPairs(rows)) {
                JsonNode left = pair[0];
                JsonNode right = pair[1];
                ObjectNode item = Json.obj();
                item.put("key", JsonValues.jsString(left.get("funcId")) + "->"
                        + JsonValues.jsString(right.get("funcId")));
                ObjectNode sideA = Json.obj();
                sideA.put("funcId", text(left.get("funcId")));
                sideA.set("rowNumber", rawOrNull(left.get("rowNumber")));
                sideA.put("name", text(left.get("name")));
                sideA.put("description", clip(left.get("description")));
                sideA.set("aliases", firstOf(listOf(left.get("aliases")), 8));
                item.set("a", sideA);
                // b 侧刻意不带 rowNumber：finding 锚定在 a 行，b 只需要能标注「另一个是谁」
                ObjectNode sideB = Json.obj();
                sideB.put("funcId", text(right.get("funcId")));
                sideB.put("name", text(right.get("name")));
                sideB.put("description", clip(right.get("description")));
                sideB.set("aliases", firstOf(listOf(right.get("aliases")), 8));
                item.set("b", sideB);
                items.add(item);
            }
        }
        items.sort(Comparator.comparing(QualitySemantic::sortKey));
        return items;
    }

    /**
     * 跨功能语义判定候选：同父兄弟对（先粗筛，再按稳定顺序截断）。
     *
     * <p>两级排序口径不同，都是照抄 Node：分组键走 {@code Object.keys().sort()} 的默认码位序，
     * 组内 funcId 走 {@code localeCompare}（{@link JsCollations#byRoot()}）。混用会让候选对的
     * 先后顺序漂移，进而改 digest。
     */
    private static List<JsonNode[]> siblingPairs(List<JsonNode> rows) {
        Map<String, List<JsonNode>> groups = new TreeMap<>();
        for (JsonNode row : rows) {
            if (!JsonValues.truthy(row.get("funcId"))) {
                continue;
            }
            groups.computeIfAbsent(text(row.get("parentId")), key -> new ArrayList<>()).add(row);
        }
        List<JsonNode[]> pairs = new ArrayList<>();
        for (List<JsonNode> group : groups.values()) {
            if (group.size() < 2) {
                continue;
            }
            List<JsonNode> sorted = new ArrayList<>(group);
            sorted.sort(Comparator.comparing(row -> JsonValues.jsString(row.get("funcId")), JsCollations.byRoot()));
            for (int left = 0; left < sorted.size(); left += 1) {
                for (int right = left + 1; right < sorted.size(); right += 1) {
                    pairs.add(new JsonNode[]{sorted.get(left), sorted.get(right)});
                }
            }
        }
        return pairs.size() > MAX_PAIRS ? List.copyOf(pairs.subList(0, MAX_PAIRS)) : pairs;
    }

    /** {@code !row.rowStatus || RENDERABLE_STATUS.has(row.rowStatus)}：状态缺失也算可渲染。 */
    private static List<JsonNode> modelRows(JsonNode model) {
        if (!JsonValues.isObject(model) || !JsonValues.isArray(model.get("rows"))) {
            return List.of();
        }
        List<JsonNode> rows = new ArrayList<>();
        for (JsonNode row : model.get("rows")) {
            JsonNode status = row.get("rowStatus");
            if (!JsonValues.truthy(status)
                    || (status.isTextual() && SourceModel.RENDERABLE_STATUS.contains(status.textValue()))) {
                rows.add(row);
            }
        }
        return rows;
    }

    /** {@code left.key || (left.funcId + '|' + (left.rowNumber == null ? -1 : left.rowNumber))}。 */
    private static String sortKey(ObjectNode item) {
        String key = text(item.get("key"));
        if (!key.isEmpty()) {
            return key;
        }
        JsonNode rowNumber = item.get("rowNumber");
        String suffix = rowNumber == null || rowNumber.isNull() ? "-1" : JsonValues.jsString(rowNumber);
        return JsonValues.jsString(item.get("funcId")) + "|" + suffix;
    }

    // ── 采样与摘要 ──

    private record Sampled(List<ObjectNode> items, boolean truncated) {
    }

    /** 超过上限时按等距采样，保证输入确定、覆盖全表。 */
    private static Sampled sample(List<ObjectNode> items) {
        if (items.size() <= MAX_ITEMS_PER_RULE) {
            return new Sampled(items, false);
        }
        double step = items.size() / (double) MAX_ITEMS_PER_RULE;
        List<ObjectNode> picked = new ArrayList<>(MAX_ITEMS_PER_RULE);
        for (int index = 0; index < MAX_ITEMS_PER_RULE; index += 1) {
            picked.add(items.get((int) Math.floor(index * step)));
        }
        return new Sampled(picked, true);
    }

    /** {@code sha1(PROMPT_VERSION + '\0' + ruleId + '\0' + JSON.stringify(items))}。 */
    public static String digestOf(String ruleId, JsonNode items) {
        ArrayNode array = Json.arr();
        if (JsonValues.isArray(items)) {
            items.forEach(array::add);
        }
        return Json.sha1Hex(PROMPT_VERSION + "\u0000" + ruleId + "\u0000" + Json.write(array));
    }

    // ── 落盘缓存 ──

    private static Path cacheDir(Path storageDir) {
        return (storageDir == null ? Path.of(".") : storageDir).resolve("quality").resolve("llm-cache");
    }

    private static Path cachePath(Path storageDir, String ruleId, String digest) {
        return cacheDir(storageDir).resolve(ruleId + "-" + digest + ".json");
    }

    /** 读缓存：prompt 版本与 digest 都必须对上，坏文件一律当未命中（返回 null 而不是空列表）。 */
    private static List<QualityFinding> readCache(Path storageDir, String ruleId, String digest) {
        try {
            JsonNode entry = Json.readIfExists(cachePath(storageDir, ruleId, digest));
            if (!JsonValues.isObject(entry)
                    || !PROMPT_VERSION.equals(JsonValues.asText(entry.get("promptVersion")))
                    || !digest.equals(JsonValues.asText(entry.get("digest")))
                    || !JsonValues.isArray(entry.get("findings"))) {
                return null;
            }
            List<QualityFinding> findings = new ArrayList<>();
            for (JsonNode node : entry.get("findings")) {
                findings.add(QualityFinding.fromJson(node));
            }
            return findings;
        } catch (RuntimeException error) {
            return null;
        }
    }

    /** 每条规则只保留最近 {@value #CACHE_KEEP_PER_RULE} 份（按 mtime 倒序）。 */
    private static void pruneCache(Path storageDir, String ruleId) {
        List<Path> files;
        try (Stream<Path> stream = Files.list(cacheDir(storageDir))) {
            files = stream
                    .filter(path -> path.getFileName().toString().startsWith(ruleId + "-"))
                    .sorted(Comparator.comparingLong(QualitySemantic::mtimeMillis).reversed())
                    .toList();
        } catch (IOException | RuntimeException error) {
            return;
        }
        int from = Math.min(CACHE_KEEP_PER_RULE, files.size());
        for (Path path : files.subList(from, files.size())) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException | RuntimeException error) {
                // 清理失败不影响主流程
                break;
            }
        }
    }

    private static void writeCache(Path storageDir, String ruleId, String digest, List<QualityFinding> findings) {
        try {
            Files.createDirectories(cacheDir(storageDir));
            ObjectNode entry = Json.obj();
            entry.put("promptVersion", PROMPT_VERSION);
            entry.put("ruleId", ruleId);
            entry.put("digest", digest);
            entry.put("createdAt", Timestamps.now());
            ArrayNode array = Json.arr();
            findings.forEach(finding -> array.add(finding.toJson()));
            entry.set("findings", array);
            Files.writeString(cachePath(storageDir, ruleId, digest), Json.writePretty(entry),
                    StandardCharsets.UTF_8);
            pruneCache(storageDir, ruleId);
        } catch (IOException | RuntimeException error) {
            // 缓存写失败只影响下次命中率
        }
    }

    private static long mtimeMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException error) {
            return 0L;
        }
    }

    // ── 模型回包解析 ──

    /** 先剥 markdown 代码块，再取首个 {@code &#123;} 到最后一个 {@code &#125;}；解析不出就返回 null。 */
    static JsonNode parseJsonLoose(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return null;
        }
        Matcher fenced = FENCED_JSON.matcher(value);
        String body = fenced.find() ? fenced.group(1) : value;
        int start = body.indexOf('{');
        int end = body.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            return Json.read(body.substring(start, end + 1));
        } catch (RuntimeException error) {
            return null;
        }
    }

    /** LLM 结论 → finding。 */
    private static List<QualityFinding> makeFindings(QualityRule rule, List<ObjectNode> items, JsonNode payload) {
        JsonNode issues = payload != null && JsonValues.isArray(payload.get("issues"))
                ? payload.get("issues") : Json.arr();
        List<QualityFinding> findings = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (JsonNode issue : issues) {
            double index = JsonValues.jsNumber(field(issue, "index"));
            if (!JsonValues.isJsInteger(index) || index < 0 || index >= items.size()) {
                continue;
            }
            if (!seen.add((int) index)) {
                continue;
            }
            ObjectNode item = items.get((int) index);
            String reason = text(field(issue, "reason"));
            if (reason.isEmpty()) {
                reason = rule.description();
            }
            // 留空时由 buildFinding 按模式选增强提示里的建议文案
            String suggestion = text(field(issue, "suggestion"));
            if ("R01".equals(rule.id())) {
                findings.add(buildFinding(rule, rowTarget(item), "llm",
                        funcLabel(item) + "：" + reason, suggestion, null));
                continue;
            }
            if ("R02".equals(rule.id())) {
                JsonNode conflicts = field(issue, "conflicts");
                ArrayNode pairs = Json.arr();
                List<String> parts = new ArrayList<>();
                if (JsonValues.isArray(conflicts)) {
                    for (JsonNode conflict : conflicts) {
                        String negative = text(field(conflict, "negative"));
                        String alias = text(field(conflict, "alias"));
                        if (negative.isEmpty() && alias.isEmpty()) {
                            continue;
                        }
                        ObjectNode pair = Json.obj();
                        pair.put("negative", negative);
                        pair.put("alias", alias);
                        pairs.add(pair);
                        parts.add(negative + "|" + alias);
                    }
                }
                if (pairs.isEmpty()) {
                    continue;
                }
                ObjectNode values = Json.obj();
                values.put("mode", "semantic");
                values.set("conflicts", pairs);
                findings.add(buildFinding(rule, rowTarget(item), "llm:" + String.join(";", parts),
                        funcLabel(item) + "：" + reason, suggestion, values));
                continue;
            }
            // R03 / R04：成对判定，锚定在 a 行，记录另一功能
            JsonNode conflict = field(issue, "conflict");
            if (conflict != null && conflict.isBoolean() && !conflict.booleanValue()) {
                continue;
            }
            ObjectNode sideA = (ObjectNode) item.get("a");
            ObjectNode sideB = (ObjectNode) item.get("b");
            ObjectNode values = Json.obj();
            values.put("mode", "semantic");
            values.set("otherFuncId", sideB.get("funcId").deepCopy());
            values.set("otherName", sideB.get("name").deepCopy());
            findings.add(buildFinding(rule, rowTarget(sideA), "llm:" + JsonValues.jsString(sideB.get("funcId")),
                    funcLabel(sideA) + " 与 " + funcLabel(sideB) + "：" + reason, suggestion, values));
        }
        return findings;
    }

    private static QualityFinding buildFinding(QualityRule rule, Map<String, Object> target, String discriminator,
                                               String message, String suggestion, ObjectNode values) {
        // 增强提示与建议文案都随 finding 模式（exact / semantic）变化
        EnhanceTrigger trigger = QualityRules.enhanceFor(rule, values == null ? null : JsonValues.asText(values.get("mode")));
        String id = QualityFinding.fingerprint(rule.id(), target, discriminator);
        String chosen = suggestion;
        if (chosen.isEmpty()) {
            chosen = trigger == null || trigger.suggestion() == null ? "" : trigger.suggestion();
        }
        if (chosen.isEmpty()) {
            chosen = rule.suggestion() == null ? "" : rule.suggestion();
        }
        return QualityFinding.semantic(id, rule, rule.title(), message, chosen, target, values, trigger);
    }

    /** 目标功能标注：名称（功能ID），保证问题文案里永远写明「是哪个对象」。 */
    private static String funcLabel(JsonNode item) {
        String name = text(item == null ? null : item.get("name"));
        String funcId = text(item == null ? null : item.get("funcId"));
        if (!name.isEmpty() && !funcId.isEmpty()) {
            return name + "（" + funcId + "）";
        }
        return name.isEmpty() ? funcId : name;
    }

    private static Map<String, Object> rowTarget(JsonNode item) {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("kind", "row");
        target.put("funcId", text(item.get("funcId")));
        target.put("rowNumber", plainValue(item.get("rowNumber")));
        target.put("nodeTitle", text(item.get("name")));
        return target;
    }

    // ── 执行编排 ──

    private static RuleOutcome runRule(String ruleId, JsonNode model, Options options) {
        QualityRule rule = QualityRules.ruleForId(ruleId);
        List<ObjectNode> all = collectItems(model, ruleId);
        if (rule == null || all.isEmpty()) {
            return new RuleOutcome(ruleId, "empty", 0, "", false, null, List.of());
        }
        Sampled sampled = sample(all);
        ArrayNode items = Json.arr();
        sampled.items().forEach(items::add);
        String digest = digestOf(ruleId, items);
        List<QualityFinding> cached = readCache(options.storageDir(), ruleId, digest);
        if (cached != null) {
            return new RuleOutcome(ruleId, "cached", cached.size(), digest, sampled.truncated(), null, cached);
        }
        if (options.callLlm() == null && !llmRouted(options.llmClient())) {
            return new RuleOutcome(ruleId, "skipped", 0, digest, sampled.truncated(), "LLM_UNAVAILABLE", List.of());
        }
        // 显式下发 index：模型只需回填序号，不再依赖自己数数组位置（否则会锚定到别的功能/功能对）
        ArrayNode promptItems = Json.arr();
        for (int index = 0; index < sampled.items().size(); index += 1) {
            ObjectNode item = Json.obj();
            item.put("index", index);
            item.setAll(sampled.items().get(index));
            promptItems.add(item);
        }
        String prompt = PROMPTS.get(ruleId) + "\n\n待判定项（JSON，index 为序号）：\n" + Json.write(promptItems);
        try {
            String raw = options.callLlm() != null
                    ? options.callLlm().call(ruleId, prompt, SYSTEM)
                    : options.llmClient().chat(prompt, SYSTEM, new LlmClient.Options(4096, 0, 0));
            List<QualityFinding> findings = makeFindings(rule, sampled.items(), parseJsonLoose(raw));
            writeCache(options.storageDir(), ruleId, digest, findings);
            return new RuleOutcome(ruleId, "ran", findings.size(), digest, sampled.truncated(), null, findings);
        } catch (RuntimeException error) {
            return new RuleOutcome(ruleId, "failed", 0, digest, sampled.truncated(), errorCode(error), List.of());
        }
    }

    /**
     * 执行全部语义规则。
     *
     * @param model 源模型（{@code SourceModel.normalize} 的产物）；为 null 时直接返回空结果
     */
    public static Result run(JsonNode model, Options options) {
        Options opts = options == null ? new Options(null, null, null) : options;
        boolean llmAvailable = opts.callLlm() != null || llmRouted(opts.llmClient());
        // Node: const model = (input && input.model) || null; if (!model) → 直接返回空结果
        if (!JsonValues.truthy(model)) {
            return new Result(List.of(), List.of(), llmAvailable, PROMPT_VERSION);
        }
        List<Future<RuleOutcome>> futures = new ArrayList<>();
        for (String ruleId : SEMANTIC_RULE_IDS) {
            futures.add(POOL.submit(() -> runRule(ruleId, model, opts)));
        }
        List<QualityFinding> findings = new ArrayList<>();
        List<RuleOutcome> rules = new ArrayList<>();
        try {
            for (Future<RuleOutcome> future : futures) {
                RuleOutcome outcome = future.get();
                rules.add(outcome);
                findings.addAll(outcome.findings());
            }
        } catch (InterruptedException error) {
            futures.forEach(future -> future.cancel(true));
            Thread.currentThread().interrupt();
            throw new IllegalStateException("语义质检被中断", error);
        } catch (ExecutionException error) {
            futures.forEach(future -> future.cancel(true));
            // Node 侧 Promise.all 同样整体 reject：单条规则内部已 try/catch，走到这里说明采集阶段就炸了
            throw error.getCause() instanceof RuntimeException runtime
                    ? runtime : new IllegalStateException(error.getCause());
        }
        rules.sort(Comparator.comparing(RuleOutcome::ruleId));
        return new Result(findings, rules, llmAvailable, PROMPT_VERSION);
    }

    private static boolean llmRouted(LlmClient client) {
        return client != null && client.route() != null;
    }

    /** {@code (error && error.code) || (error && error.message) || 'LLM_FAILED'}。 */
    private static String errorCode(Throwable error) {
        if (error instanceof GraphBuilderException exception
                && exception.code() != null && !exception.code().isEmpty()) {
            return exception.code();
        }
        String message = error.getMessage();
        return message == null || message.isEmpty() ? "LLM_FAILED" : message;
    }

    // ── JS 语义小工具 ──

    /** {@code value == null ? '' : String(value).trim()}——JSON null 得到空串，不是字面量 {@code "null"}。 */
    private static String text(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode() ? "" : JsonValues.jsString(value).trim();
    }

    /** {@code issue && issue[key]}：issue 本身为假值时整个表达式的值是 issue，而不是 undefined。 */
    private static JsonNode field(JsonNode holder, String key) {
        if (holder == null || holder.isMissingNode()) {
            return null;
        }
        return JsonValues.truthy(holder) ? holder.get(key) : holder;
    }

    private static String clip(JsonNode value) {
        String text = text(value);
        return text.length() > TEXT_LIMIT ? text.substring(0, TEXT_LIMIT) + "…" : text;
    }

    /** {@code (Array.isArray(list) ? list : []).map(text).filter(Boolean)}。 */
    private static ArrayNode listOf(JsonNode list) {
        ArrayNode result = Json.arr();
        if (JsonValues.isArray(list)) {
            for (JsonNode item : list) {
                String value = text(item);
                if (!value.isEmpty()) {
                    result.add(value);
                }
            }
        }
        return result;
    }

    private static ArrayNode firstOf(ArrayNode list, int limit) {
        if (list.size() <= limit) {
            return list;
        }
        ArrayNode result = Json.arr();
        for (int index = 0; index < limit; index += 1) {
            result.add(list.get(index));
        }
        return result;
    }

    /** {@code value == null ? null : value}（保留原始 JSON 字面量，null/缺失写成 JSON null）。 */
    private static JsonNode rawOrNull(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode() ? NullNode.getInstance() : value.deepCopy();
    }

    /**
     * target 里的原始值：Node 侧是 JS 值直接进对象，Java 侧要还原成能被 Jackson 写回同一字面量的类型。
     * 整值浮点降级为 long，避免 {@code 4.0} 写成 {@code "4.0"}（JS 写 {@code 4}）。
     */
    private static Object plainValue(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        if (value.isFloatingPointNumber()) {
            double number = value.doubleValue();
            if (Double.isFinite(number) && number == Math.rint(number) && Math.abs(number) < 9.0e15) {
                return (long) number;
            }
        }
        return Json.mapper().convertValue(value, Object.class);
    }
}

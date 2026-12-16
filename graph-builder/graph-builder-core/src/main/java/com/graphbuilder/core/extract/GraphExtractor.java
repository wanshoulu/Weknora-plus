package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * {@code tools/graph-extractor.js} 的 {@code GraphExtractor}：LLM 驱动的实体 / 关系抽取管线。
 *
 * <p>Node 侧是一个 1829 行 / 30 个方法的类，其中<b>只有 7 个方法真的出网</b>
 * （{@code _callLLM} / {@code _extractBatch} / {@code _runExtraction} / {@code extractFromContent} /
 * {@code extractFromDocsResumable} / {@code _repairOrphansAndGaps} /
 * {@code _discoverCrossChunkRelations}）；<b>另外 23 个是确定性方法</b>——
 * 类型容错匹配、条目归一、截断抢救、回包解析、两段 prompt 组装、实体消解、冲突归约、
 * 乱码恢复、合并名归一、四条类型提升 / 唯一性守卫、端点约束守卫与对齐、路径字段填充、
 * 文件名实体守卫、路径补边、跳级边去冗余。两批<b>都已落地</b>（批次 3D-2a + 3D-2b），
 * 走同一份确定性 golden 对拍（{@code parity/dump-graphextractor.js}，十七段 344 例）。
 *
 * <h2>出网方法的四个接缝（3D-2b）</h2>
 * <ul>
 *   <li>{@link LlmCall} —— {@code _callLLM} 的替身。生产实现是 {@link RoutedExtractorLlm}，
 *       <b>不复用</b> {@code core/llm} 的 {@code LlmClient}：那是 {@code callLLMJson}，
 *       与 {@code _callLLM} 有六处分叉（见 {@link RoutedExtractorLlm} 的类 javadoc）。</li>
 *   <li>{@link Sleeper} —— {@code await new Promise(r => setTimeout(r, 2000))} 的重试退避。
 *       对拍注入记录型 fake，golden 用 {@code sleeps} 数组钉住退避次数与毫秒数。</li>
 *   <li>{@link Clock} —— {@code Date.now()}（{@code stats.timeMs}）与
 *       {@code new Date().toISOString()}（{@code stats.builtAt}）。对拍钉成固定时刻，
 *       于是 {@code timeMs} 恒 0。</li>
 *   <li>{@link Executor} —— {@code extractFromDocsResumable} 的受限并发 worker 池。
 *       生产用一次性 {@code newFixedThreadPool(concurrency)}（方法退出即 {@code shutdown}），
 *       对拍注入 {@code Runnable::run}（直接执行器）⇒ worker 逐个跑到底。</li>
 * </ul>
 *
 * <p>⚠ <b>并发口径（已登记的偏离）</b>：Node 的 worker 池在「假 {@code _callLLM} 立即 resolve」时
 * 会先由 C 个 worker 各发起一次调用再按序合并，Java 的直接执行器则是<b>一个 worker 跑完全部块</b>。
 * 两侧的<b>调用顺序都是 doc 下标序</b>、{@code rawEntities} 的累积序也相同，
 * 但 prompt 里那段「已抽取实体」上下文在 C &gt; 1 时不同（Node 滞后 C 块、Java 滞后 1 块）。
 * 该上下文在 Node 生产路径上本就依赖真实网络时序 ⇒ <b>不是契约</b>：
 * golden 只对 {@code concurrency = 1} 的用例记 prompt 全文，C &gt; 1 的只记 doc 序列。
 *
 * <h2>为什么实体与关系用 {@link ObjectNode} 而不是 POJO</h2>
 * 三个理由，缺一个都会分叉：
 * <ol>
 *   <li><b>键序即契约</b>：{@code _coerceEntity} 产出 {@code name,type,description,sourceDoc,
 *       sourceChunk,confidence[,fields]}，而 {@code _attachOrphansFromPaths} 补出来的边是
 *       {@code source,target,type,sourceDoc,confidence}（与 {@code _coerceRelation} 的
 *       {@code source,type,target,…} <b>顺序不同</b>）。POJO + Jackson 注解表达不了
 *       「同一个类型在不同构造点有不同键序」。</li>
 *   <li><b>就地改写</b>：守卫链大半是「返回 relations、就地改 entities」的形态
 *       （{@code _normalizeMergedNames} 改 {@code e.name}、{@code _enforceRootUniqueness} 改
 *       {@code e.type}、{@code _fillFieldsFromPaths} 补 {@code e.fields}），
 *       而且 {@code _enforceRelationEndpoints} 的换向修复是<b>原地交换 r.source 与 r.target</b>
 *       ——键位不动，只换值。POJO 也能做，但「键位不动」这件事在 ObjectNode 上是天然成立的。</li>
 *   <li><b>对象身份</b>：{@code _resolveEntities} 的 {@code resolved[seen[key]]}、
 *       {@code _detectAndResolveConflicts} 的 {@code entityKeep.has(e)}、
 *       {@code _enforceRootUniqueness} 的 {@code e !== keep} 全是<b>引用相等</b>。
 *       Jackson 的 {@code ObjectNode.equals} 比的是<b>内容</b>，所以这些位置一律用
 *       {@link IdentityHashMap} 撑的集合，不能用 {@code HashSet}。</li>
 * </ol>
 *
 * <h2>三处「Node 的写法看起来是 bug、但必须照抄」</h2>
 * <ul>
 *   <li>{@code _resolveEntities} 的 {@code if (e.name.length > existE.name)}：左边是数字、
 *       右边是<b>字符串</b> ⇒ JS 把右边 {@code ToNumber} 成 {@code NaN} ⇒ 比较<b>恒为假</b>。
 *       于是注释里那句「保留更长的名称作为规范名（更具体）」<b>从没生效过</b>。
 *       唯一能让它为真的形状是既有实体的原始名恰好是纯数字串（{@code '0004'} → 4）。
 *       golden 用 {@code fuzzyMergeKeepsShorterExistingName} 与
 *       {@code numericExistingNameEnablesLengthCompare} 两例把这两个方向都钉住（台账 #186）。</li>
 *   <li>{@code _detectAndResolveConflicts} 的关系去重键是 {@code src::tgt::type}，
 *       而 {@code _discoverCrossChunkRelations} 的是 {@code src::type::tgt}——<b>两套口径</b>。
 *       照抄，不统一（统一会让跨块补抽的去重范围悄悄变大）。</li>
 *   <li>{@code _enforceRelationEndpoints} 的 {@code candidates} 过滤没判 {@code d} 是否为空。
 *       {@code relationTypes} 的值恒是对象，所以这条永远不会炸；照抄不加守卫。</li>
 * </ul>
 *
 * <h2>普通对象字面量 vs {@code Map}：原型链上的 12 个键（台账 #187）</h2>
 * Node 侧所有索引都是 {@code var x = {}} 建的普通对象，且<b>大量位置直接 {@code x[key]} 读</b>
 * （没有 {@code hasOwnProperty} 守卫）。于是实体名一旦归一成 {@code toString} / {@code constructor}
 * / {@code valueOf} 这类 {@code Object.prototype} 上的键，读到的是<b>继承来的函数</b>：
 * 它是真值（{@code !typeByName[norm]} 为假 ⇒ 不登记），又永不等于任何字符串
 * （{@code source_types.indexOf(fn) === -1}）。Java 的 {@code HashMap} 没有原型链，
 * 这些键一律读到 {@code null} ⇒ <b>Java 更宽松</b>（Node 会把这条边当非法组合丢弃，Java 原样保留）。
 * 本类<b>不模拟原型链</b>：抽取对象是中文菜单功能名，归一后撞上这 12 个 ASCII 标识符的概率为零，
 * 而模拟要在 18 张索引表上逐处加分支，收益与风险不成比例。
 * 口径与 {@code docs/03-parity-testing.md} §7 #176 同类（golden 照不到 ⇒ 另写自检）。
 *
 * <h2>JS 正则的三处口径</h2>
 * <ul>
 *   <li><b>{@code \s} 比 Java 宽</b>：JS 的 {@code \s} = WhiteSpace + LineTerminator，
 *       含 {@code U+00A0} / {@code U+2028} / {@code U+2029} / {@code U+FEFF} / {@code U+3000}，
 *       而 Java 的 {@code \s} 只认 {@code [ \t\n\x0B\f\r]}。本类一律用 {@link #JS_SPACE}
 *       显式列出（{@code _matchType} 的分隔符压缩、{@code _normalizeEntityName} 的空白折叠、
 *       {@code _repairMojibakeNames} 的通配否定类三处）。台账 #177 的同源问题。</li>
 *   <li><b>{@code $} 必须写成 {@code \z}</b>：Java 的 {@code $} 还认「末尾的最后一个行终止符之前」，
 *       而行终止符集<b>含 {@code U+0085}(NEL)}</b>。{@code _normalizeEntityName} 的尾标点正则
 *       与 {@code _stripCommonSuffix} 的后缀正则都受影响；{@code _dropFilenameEntities} 的
 *       {@code /#chunk\d+$/i} 与 {@code /\.[a-z0-9]+$/i} 走 {@code find()}，同样必须 {@code \z}。
 *       与台账 #174 / #184 是同一对镜像。</li>
 *   <li><b>{@code ```` ```json ```` 围栏里的 {@code \s*} 用 Java 的窄集是等价的</b>：
 *       紧跟其后的 {@code group(1)} 一定会被 {@code jsTrim} 一次，而 {@code jsTrim} 的字符集
 *       就是 JS 的 {@code \s} ⇒ 少剥的那几个宽空白字符会在 trim 时被剥掉，两侧产物相同。
 *       golden 的 {@code fencedNbspAfterTag} 钉住这条等价性（与
 *       {@code GraphQualityTools.FENCED_JSON} 保持同一写法，避免同一条 Node 正则在 Java 侧有两副面孔）。</li>
 * </ul>
 *
 * <h2>日志也是契约</h2>
 * 统一日志改造后本类的每条守卫日志都走 {@code AppLog}（模块名 {@code graph-extractor}），
 * 并且都带一个<b>别处观察不到的计数</b>：
 * {@code _fillFieldsFromPaths} 的 {@code overridden}（源路径权威覆盖数）、
 * {@code _enforceRelationEndpoints} 的 swapped / retyped / dropped、
 * {@code _dropRedundantAncestorEdges} 的 dropped / edits、
 * {@code _attachOrphansFromPaths} 的 attached / createdCount。
 * 逐条明细（守卫计数、归一、补边）降到 {@code debug}，只在真的丢数据 / 抢解析失败时才
 * {@code warn}，出网失败与解析失败才 {@code error}——线上默认 {@code info} 级不再被
 * 每次抽取刷十几行。golden 逐例记录 {@code logs} 数组并逐字比对；做法与批次 3B-2 的
 * {@code PartitionedAudit} 注入 {@code Sleeper} / executor 同源。
 *
 * <p>⚠ 日志行里 ISO 时间戳、{@code "stack"} 与引擎自带的 {@code "error"} 文案不可移植，
 * 对拍两侧都过 {@code GraphExtractorGolden.eraseVolatile} 折成 {@code <iso>} / {@code <stack>} /
 * {@code <syntax>}（台账 #166 / #175 的既定口径），{@code outputSnippet} 等预览字段照样逐字比。
 */
public final class GraphExtractor {

    /**
     * 日志接缝：默认落 {@link AppLog} 的全局输出端，对拍时换成收集器。
     *
     * <p>⚠ 只收 <b>error 级</b>——Node 侧 {@code parity/dump-graphextractor.js} 打桩的是
     * {@code console.error}，而统一日志改造后 {@code log.debug} 走 {@code console.log}、
     * {@code log.warn} 走 {@code console.warn}，两者都不进 golden 的 {@code logs} 数组。
     */
    @FunctionalInterface
    public interface LogSink {
        void line(String message);
    }

    private static final LogSink DEFAULT_SINK = line -> AppLog.defaultSink().write("error", line);

    /**
     * Node 的 {@code _callLLM(prompt, systemPrompt)} 接缝。
     *
     * <p>返回 {@code null} 表示 JS 的 {@code undefined}（{@code choices[0].message.content} 缺失），
     * 调用方随后对它调 {@code .match()} 会抛 TypeError——{@link #parseLlmOutput} 复刻这一步，
     * <b>不</b>把 {@code null} 折成空串（空串会走 {@code parseError} 分支，错误文案与 Node 分叉）。
     * 失败一律抛 {@link LlmCallException}，因为 Node 侧的四条 catch 都要读 {@code e.message}。
     */
    @FunctionalInterface
    public interface LlmCall {
        String call(String prompt, String systemPrompt);
    }

    /** Node 的 {@code await new Promise(function (r) { setTimeout(r, ms); })}。 */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis);
    }

    /** Node 的 {@code Date.now()} 与 {@code new Date().toISOString()}——两次<b>独立</b>读表。 */
    public interface Clock {
        long nowMillis();

        String isoTimestamp();
    }

    /** 生产默认的退避：真睡。中断只复位标志不抛（Node 的 setTimeout 不会失败）。 */
    public static final Sleeper THREAD_SLEEPER = millis -> {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    };

    /** 生产默认的时钟。 */
    public static final Clock SYSTEM_CLOCK = new Clock() {

        @Override
        public long nowMillis() {
            return System.currentTimeMillis();
        }

        @Override
        public String isoTimestamp() {
            return Timestamps.iso(Instant.now());
        }
    };

    /**
     * {@code _callLLM} reject 出来的错误。{@link #jsName()} 是 JS 的 {@code error.name}
     * （{@code Error} / {@code SyntaxError} / {@code TypeError}）——golden 的 {@code throws}
     * 段按 {@code {name, message}} 逐字对拍，缺了 name 就分不出「路由没配」与「回包坏了」。
     */
    public static final class LlmCallException extends RuntimeException
            implements com.graphbuilder.core.error.JsErrorName {

        private final String jsName;
        private final Integer statusCode;

        public LlmCallException(String jsName, String message) {
            this(jsName, message, null);
        }

        /**
         * @param statusCode Node 的 {@code Object.assign(new Error(…), {statusCode})}；
         *                   只有「HTTP 状态码非 200」这条支路会带，其余为 null
         */
        public LlmCallException(String jsName, String message, Integer statusCode) {
            super(message);
            this.jsName = jsName;
            this.statusCode = statusCode;
        }

        @Override
        public String jsName() {
            return jsName;
        }

        public Integer statusCode() {
            return statusCode;
        }

        /** Node 的 {@code Object.assign(new Error(…), {statusCode})}：只有非 200 那条支路会挂。 */
        @Override
        public Integer jsStatus() {
            return statusCode;
        }
    }

    /** {@code opts.onDocDone(doc.id, entities, relations)}：调用方落 checkpoint。 */
    @FunctionalInterface
    public interface DocDone {
        void onDocDone(String id, List<ObjectNode> entities, List<ObjectNode> relations);
    }

    /** {@code opts.onGleanStart(gleanDocs.length)}。 */
    @FunctionalInterface
    public interface GleanStart {
        void onGleanStart(int total);
    }

    /** {@code opts.onGleanDone(doc.id, entities, relations)}：调用方落 glean checkpoint。 */
    @FunctionalInterface
    public interface GleanDone {
        void onGleanDone(String id, List<ObjectNode> entities, List<ObjectNode> relations);
    }

    /**
     * {@code extractFromDocsResumable(docs, options)} 的 {@code options}。
     *
     * <p>{@code gleaning} / {@code concurrency} 保留成 {@link JsonNode} 而不是 {@code boolean} /
     * {@code int}：Node 的判据是 {@code opts.gleaning !== false}（<b>严格</b>比较，
     * 于是 {@code null} / {@code 0} / {@code "false"} 都算「开启」）与
     * {@code Number(opts.concurrency) || 3}（于是 {@code 0} 落回默认 3 而不是被 {@code max(1,…)} 兜住）。
     * 拆成原生类型就把这两条 JS 口径抹平了。
     */
    public static final class ResumableOptions {

        private JsonNode gleaning;
        private JsonNode concurrency;
        private JsonNode completed;
        private JsonNode gleaned;
        private DocDone onDocDone;
        private GleanStart onGleanStart;
        private GleanDone onGleanDone;

        public ResumableOptions() {
        }

        /** 从 golden 的 {@code args.callOptions} 形状（纯 JSON）拷一份。 */
        public static ResumableOptions from(JsonNode options) {
            JsonNode opts = JsonValues.orObject(options);
            ResumableOptions copy = new ResumableOptions();
            copy.gleaning = opts.get("gleaning");
            copy.concurrency = opts.get("concurrency");
            copy.completed = opts.get("completed");
            copy.gleaned = opts.get("gleaned");
            return copy;
        }

        public ResumableOptions onDocDone(DocDone callback) {
            this.onDocDone = callback;
            return this;
        }

        public ResumableOptions onGleanStart(GleanStart callback) {
            this.onGleanStart = callback;
            return this;
        }

        public ResumableOptions onGleanDone(GleanDone callback) {
            this.onGleanDone = callback;
            return this;
        }

        public DocDone docDone() {
            return onDocDone;
        }

        public GleanStart gleanStart() {
            return onGleanStart;
        }

        public GleanDone gleanDone() {
            return onGleanDone;
        }

        public JsonNode concurrency() {
            return concurrency;
        }

        public JsonNode completed() {
            return completed;
        }

        public JsonNode gleaned() {
            return gleaned;
        }

        /** {@code opts.gleaning} 原值（判据见 {@link #gleaningEnabled()}）。 */
        public JsonNode gleaning() {
            return gleaning;
        }

        /** {@code opts.gleaning !== false}。 */
        boolean gleaningEnabled() {
            return GraphExtractor.gleaningEnabled(gleaning);
        }

        /**
         * 七个槽位的只读快照，<b>键序 = Node 那个对象字面量的书写序</b>
         * （{@code gleaning, concurrency, completed, gleaned, onDocDone, onGleanStart, onGleanDone}）。
         *
         * <p>批次 3D-3 加的：{@link ResumableOptions} 随
         * {@code ExtractEngineFactory.ExtractEngine} 一起暴露给宿主，而宿主实现在
         * {@code com.graphbuilder.server} 包外，够不到包级访问器——于是上面那批访问器一并转
         * {@code public}，这里再补一个「整份 opts 的 JS 视图」。
         * {@code POST /extract} 的路由面对拍就是靠它逐字记下 {@code Object.keys(opts)}
         * 与四个数据槽的值；三个回调槽记成 {@code typeof === 'function'} 的布尔值——与生成器里
         * {@code hooks: {onDocDone: typeof op.onDocDone === 'function', …}} 同形。
         *
         * <p>纯只读、不参与任何抽取判定，因此内核的 379 例语料不受影响。
         */
        public ObjectNode snapshot() {
            ObjectNode json = Json.obj();
            json.set("gleaning", gleaning);
            json.set("concurrency", concurrency);
            json.set("completed", completed);
            json.set("gleaned", gleaned);
            json.put("onDocDone", onDocDone != null);
            json.put("onGleanStart", onGleanStart != null);
            json.put("onGleanDone", onGleanDone != null);
            return json;
        }
    }

    /** {@code opts.gleaning !== false}（严格比较：只有 JSON 的 {@code false} 才关掉 gleaning）。 */
    static boolean gleaningEnabled(JsonNode gleaning) {
        return !(gleaning != null && gleaning.isBoolean() && !gleaning.booleanValue());
    }

    /**
     * {@code Math.max(1, Math.min(Number(opts.concurrency) || 3, 8))}。
     *
     * <p>⚠ {@code Number(0) || 3} 是 <b>3</b>（0 是假值）⇒ 传 0 拿到的是默认 3，
     * 不是「夹到 1」；{@code Math.max(1, …)} 只兜住负数。NaN（缺键 / 非数字）同样落回 3。
     * 小数向上取整：Node 的 {@code for (w = 0; w < 2.5; w++)} 会起 3 个 worker。
     */
    static int clampConcurrency(JsonNode concurrency) {
        double value = concurrency == null ? Double.NaN : JsonValues.jsNumber(concurrency);
        double orDefault = Double.isNaN(value) || value == 0d ? 3d : value;
        return (int) Math.ceil(Math.max(1d, Math.min(orDefault, 8d)));
    }

    /** JS 的 {@code \s}（= {@code String.prototype.trim()} 的字符集），比 Java 的宽。 */
    static final String JS_SPACE =
            "\t\n\u000b\f\r \u00a0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200a"
                    + "\u2028\u2029\u202f\u205f\u3000\ufeff";

    /** 乱码替换符：{@code _repairMojibakeNames} / {@code _promoteTopLevelDomains} 的证据门禁。 */
    static final char REPLACEMENT_CHAR = '\uFFFD';

    // ── 默认 schema（知识图谱口径；组织图谱资产由 /extract 注入模板派生表） ──

    /** Node: {@code ENTITY_TYPES}。键序即 {@code Object.keys} 序，会直接进 prompt。 */
    public static final ObjectNode ENTITY_TYPES = buildEntityTypes();

    /** Node: {@code RELATION_TYPES}。同上。 */
    public static final ObjectNode RELATION_TYPES = buildRelationTypes();

    private static ObjectNode buildEntityTypes() {
        ObjectNode types = Json.obj();
        types.set("Concept", entityTypeDef("抽象概念、理论、思想",
                "transformer, attention mechanism, gradient descent"));
        types.set("Method", entityTypeDef("具体方法、算法、技术", "SGD, Adam optimizer, backpropagation"));
        types.set("Tool", entityTypeDef("工具、框架、库", "PyTorch, TensorFlow, Jupyter"));
        types.set("Person", entityTypeDef("人物、研究者", "Geoffrey Hinton, Yann LeCun"));
        types.set("Organization", entityTypeDef("组织、机构", "OpenAI, Google Brain"));
        return types;
    }

    private static ObjectNode entityTypeDef(String desc, String examples) {
        ObjectNode def = Json.obj();
        def.put("desc", desc);
        def.put("examples", examples);
        return def;
    }

    private static ObjectNode buildRelationTypes() {
        ObjectNode types = Json.obj();
        types.set("INCLUDES", relationTypeDef("包含关系，整体包含部分", "transformer INCLUDES self-attention"));
        types.set("PRECEDES", relationTypeDef("前驱关系，A 是 B 的前置或历史基础", "RNN PRECEDES transformer"));
        types.set("RELATES_TO", relationTypeDef("相关关系，两个概念紧密关联",
                "self-attention RELATES_TO multi-head attention"));
        types.set("USES", relationTypeDef("使用关系，方法使用工具或另一个方法", "GPT USES transformer"));
        types.set("DERIVES_FROM", relationTypeDef("派生关系，B 从 A 派生或改进", "Adam DERIVES_FROM SGD"));
        types.set("PREREQUISITE_FOR", relationTypeDef("前置知识关系，理解 A 是理解 B 的前提",
                "attention PREQUISITE_FOR transformer"));
        return types;
    }

    private static ObjectNode relationTypeDef(String desc, String example) {
        ObjectNode def = Json.obj();
        def.put("desc", desc);
        def.put("example", example);
        return def;
    }

    // ── 正则（逐条对齐 Node 的字面量） ──

    /** {@code /[\(（][^\)）]*[\)）]/g}：去括号后缀（半角与全角括号可交叉配对）。 */
    private static final Pattern PAREN_SUFFIX = Pattern.compile("[\\(（][^\\)）]*[\\)）]");

    /** {@code /\s+/g}，但用 JS 的宽空白集。 */
    private static final Pattern JS_SPACES_RUN = Pattern.compile("[" + JS_SPACE + "]+");

    /** {@code /[、，。：:；;·\-_]+$/}：⚠ 必须 {@code \z}，Java 的 {@code $} 会认 NEL 之前的位置。 */
    private static final Pattern TRAILING_PUNCT = Pattern.compile("[、，。：:；;·\\-_]+\\z");

    /** {@code /(app|application|系统|平台|服务|功能|模块|service|system|module)$/i}。 */
    private static final Pattern COMMON_SUFFIX = Pattern.compile(
            "(app|application|系统|平台|服务|功能|模块|service|system|module)\\z",
            Pattern.CASE_INSENSITIVE);

    /** {@code /[\s\-_]+/g}：{@code _matchType} 第三级「去分隔符后忽略大小写」。 */
    private static final Pattern MATCH_TYPE_SEP = Pattern.compile("[" + JS_SPACE + "\\-_]+");

    /** {@code /```(?:json)?\s*([\s\S]*?)```/}：模型常把 JSON 裹在 markdown 围栏里。 */
    private static final Pattern FENCED_JSON = Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)```");

    /** {@code /[\s/、,，;；·．.|｜]+/g}：{@code _normalizeMergedNames} 的分隔符集。 */
    private static final Pattern MERGED_NAME_SEP = Pattern.compile("[" + JS_SPACE + "/、,，;；·．.|｜]+");

    /** {@code /[.*+?^${}()|[\]\\]/g}：{@code _repairMojibakeNames} 构造 RegExp 前的转义集。 */
    private static final Pattern REGEX_META = Pattern.compile("[.*+?^${}()|\\[\\]\\\\]");

    /**
     * {@code /(?:^|[\n,])([^<>"\n,]{1,20}(?:>[^<>"\n,]{1,20}){1,7})(?=[\n,])/g}。
     *
     * <p>CSV 单元格边界：路径前后必须是行首 / 逗号 / 行尾。⚠ 尾部是<b>先行断言</b>，
     * 所以文档<b>最后一行没有换行时那条路径根本不参与索引</b>
     * （golden 的 {@code fillLastLineWithoutTrailingNewlineNotMatched} 钉住）。
     */
    private static final Pattern PATH_CELL =
            Pattern.compile("(?:^|[\\n,])([^<>\"\\n,]{1,20}(?:>[^<>\"\\n,]{1,20}){1,7})(?=[\\n,])");

    /** {@code /#chunk\d+$/i}：{@code /extract} 形态的 doc id 判定。 */
    private static final Pattern CHUNK_ID = Pattern.compile("#chunk\\d+\\z", Pattern.CASE_INSENSITIVE);

    /** {@code /\.[a-z0-9]+$/i}：文件名去扩展名。 */
    private static final Pattern FILE_EXT = Pattern.compile("\\.[a-z0-9]+\\z", Pattern.CASE_INSENSITIVE);

    /** 单块读取上限：{@code d.content.slice(0, 4000)}。{@code ExtractChunker} 的块长必须 ≤ 它。 */
    static final int PROMPT_CONTENT_LIMIT = 4000;
    /** 上下文实体清单的行数上限。 */
    static final int CONTEXT_ENTITY_LIMIT = 50;
    /** {@code description} 截断长度。 */
    static final int DESCRIPTION_LIMIT = 200;
    /** {@code menu} 截断长度。 */
    static final int MENU_LIMIT = 120;
    /** {@code scope_in} 截断长度。 */
    static final int SCOPE_IN_LIMIT = 8;
    /** {@code _attachOrphansFromPaths} 向上续挂的环守卫：{@code while (guardLoop++ < 8)}。 */
    private static final int ORPHAN_GUARD_LIMIT = 8;

    private final JsonNode llmRoute;
    private final LlmCall llm;
    private final int batchSize;
    private final ObjectNode entityTypes;
    private final ObjectNode relationTypes;
    private final String rootTitle;
    private final LogSink logSink;
    private final AppLogger logger;
    private final Sleeper sleeper;
    private final Clock clock;
    private final Executor executor;

    public GraphExtractor(JsonNode options) {
        this(options, null, DEFAULT_SINK);
    }

    public GraphExtractor(JsonNode options, LlmCall llmCall) {
        this(options, llmCall, DEFAULT_SINK);
    }

    public GraphExtractor(JsonNode options, LlmCall llmCall, LogSink logSink) {
        this(options, llmCall, logSink, THREAD_SLEEPER, SYSTEM_CLOCK, null);
    }

    /**
     * @param options  Node 的构造参数：{@code {llmRoute, batchSize, entityTypes, relationTypes, rootTitle}}
     * @param llmCall  出站模型的 SPI（{@code _callLLM} 的替身，生产用 {@link RoutedExtractorLlm}）；
     *                 {@code null} 表示只跑 23 个确定性方法，此时出网方法会抛
     *                 {@link IllegalStateException}
     * @param logSink  日志接缝（只收 error 级，见 {@link LogSink}）
     * @param sleeper  重试退避的接缝；{@code null} 取 {@link #THREAD_SLEEPER}
     * @param clock    {@code stats.timeMs} / {@code stats.builtAt} 的接缝；{@code null} 取 {@link #SYSTEM_CLOCK}
     * @param executor worker 池；{@code null} 表示每次调用自建一次性
     *                 {@code newFixedThreadPool(concurrency)} 并在退出时 {@code shutdown}
     */
    public GraphExtractor(JsonNode options, LlmCall llmCall, LogSink logSink,
                          Sleeper sleeper, Clock clock, Executor executor) {
        JsonNode opts = JsonValues.orObject(options);
        this.llmRoute = JsonValues.truthy(opts.get("llmRoute")) ? opts.get("llmRoute") : null;
        this.llm = llmCall;
        this.batchSize = JsonValues.truthy(opts.get("batchSize"))
                ? (int) JsonValues.jsNumber(opts.get("batchSize"))
                : 5;
        this.entityTypes = JsonValues.isObject(opts.get("entityTypes"))
                ? (ObjectNode) opts.get("entityTypes")
                : ENTITY_TYPES;
        this.relationTypes = JsonValues.isObject(opts.get("relationTypes"))
                ? (ObjectNode) opts.get("relationTypes")
                : RELATION_TYPES;
        this.rootTitle = JsonValues.truthy(opts.get("rootTitle"))
                ? JsonValues.jsString(opts.get("rootTitle"))
                : null;
        this.logSink = logSink == null ? DEFAULT_SINK : logSink;
        // 只有 error 级进 logSink（对齐 Node 的 console.error 捕获口径），其余走全局输出端
        this.logger = AppLog.createLogger("graph-extractor", (level, line) -> {
            if ("error".equals(level)) {
                this.logSink.line(line);
            } else {
                AppLog.defaultSink().write(level, line);
            }
        });
        this.sleeper = sleeper == null ? THREAD_SLEEPER : sleeper;
        this.clock = clock == null ? SYSTEM_CLOCK : clock;
        this.executor = executor;
    }

    /**
     * Node: {@code !!(this.llmRoute && this.llmRoute.apiKey)}——两条 LLM 支路的总门禁
     * （{@code _discoverCrossChunkRelations} 与 {@code _repairOrphansAndGaps} 的头道守卫）。
     *
     * <p>⚠ 判据<b>只看路由</b>，不看注入的 {@link LlmCall} 是否可用：Node 侧 {@code _callLLM}
     * 自己也会再判一次并 reject，而这两个方法<b>提前静默返回</b>（不发调用、不记日志）。
     * 把 {@code llm != null} 也算进来会让「配了路由但客户端没装配」从「静默跳过」变成「发调用」。
     */
    public boolean llmConfigured() {
        return llmRoute != null && JsonValues.truthy(llmRoute.get("apiKey"));
    }

    public ObjectNode entityTypes() {
        return entityTypes;
    }

    public ObjectNode relationTypes() {
        return relationTypes;
    }

    public String rootTitle() {
        return rootTitle;
    }

    public int batchSize() {
        return batchSize;
    }

    // ══════════════════════════ JS 语义助手 ══════════════════════════

    /** JS: {@code String(v)}（缺键 / undefined → {@code "undefined"}，JSON null → {@code "null"}）。 */
    private static String jsStr(JsonNode value) {
        return JsonValues.jsString(value);
    }

    /** JS: {@code (v || '')} 再 {@code String()}。 */
    private static String orEmpty(JsonNode value) {
        return JsonValues.truthy(value) ? JsonValues.jsString(value) : "";
    }

    private static boolean truthy(JsonNode value) {
        return JsonValues.truthy(value);
    }

    /** JS: {@code Number(v)}，缺键 / undefined → NaN（与 {@code Number(null) === 0} 不同）。 */
    private static double jsNum(JsonNode value) {
        return value == null ? Double.NaN : JsonValues.jsNumber(value);
    }

    /** JS: {@code v || fallback}（数字口径）。 */
    private static double numOr(JsonNode value, double fallback) {
        return JsonValues.truthy(value) ? JsonValues.jsNumber(value) : fallback;
    }

    /** JS: {@code s.slice(0, n)}——按 UTF-16 码元截断，超长即整串。 */
    private static String slice(String text, int limit) {
        if (text == null) {
            return "";
        }
        return text.length() <= limit ? text : text.substring(0, limit);
    }

    /** JS: {@code Object.keys(obj)}（普通对象 ⇒ 数字样式键按数值升序排最前）。 */
    private static List<String> jsKeys(Map<String, ?> map) {
        return JsonValues.jsObjectKeys(map.keySet());
    }

    private static List<String> fieldNames(JsonNode object) {
        List<String> names = new ArrayList<>();
        if (object != null && object.isObject()) {
            object.fieldNames().forEachRemaining(names::add);
        }
        return names;
    }

    /** JS: {@code s.split('>')}——保留尾部空段。 */
    private static List<String> splitGt(String text) {
        List<String> parts = new ArrayList<>();
        Collections.addAll(parts, text.split(">", -1));
        return parts;
    }

    /** JS: {@code s.split('>').map(x => x.trim())}。 */
    private static List<String> splitGtTrimmed(String text) {
        List<String> parts = splitGt(text);
        parts.replaceAll(JsonValues::jsTrim);
        return parts;
    }

    /** JS: {@code s.split('>').map(x => x.trim()).filter(Boolean)}。 */
    private static List<String> splitGtSegments(String text) {
        List<String> parts = new ArrayList<>();
        for (String part : splitGtTrimmed(text)) {
            if (!part.isEmpty()) {
                parts.add(part);
            }
        }
        return parts;
    }

    /** JS: {@code arr.indexOf(value) >= 0}（严格相等口径）。 */
    private static boolean jsContains(JsonNode array, JsonNode value) {
        if (array == null || !array.isArray()) {
            return false;
        }
        for (JsonNode item : array) {
            if (jsStrictEquals(item, value)) {
                return true;
            }
        }
        return false;
    }

    /** JS: {@code a === b}（标量比值、对象比引用）。 */
    private static boolean jsStrictEquals(JsonNode left, JsonNode right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        if (left.isTextual() && right.isTextual()) {
            return left.textValue().equals(right.textValue());
        }
        if (left.isNumber() && right.isNumber()) {
            return left.doubleValue() == right.doubleValue();
        }
        if (left.isBoolean() && right.isBoolean()) {
            return left.booleanValue() == right.booleanValue();
        }
        return false;
    }

    /** JS: {@code v.length}（非字符串 / 非数组 ⇒ undefined ⇒ 参与比较时是 NaN）。 */
    private static double jsLength(JsonNode value) {
        if (value == null || value.isMissingNode() || value.isNull()) {
            return Double.NaN;
        }
        if (value.isTextual()) {
            return value.textValue().length();
        }
        if (value.isArray()) {
            return value.size();
        }
        return Double.NaN;
    }

    private static List<ObjectNode> objectList(JsonNode array) {
        List<ObjectNode> items = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode item : array) {
                if (item instanceof ObjectNode object) {
                    items.add(object);
                }
            }
        }
        return items;
    }

    private static ArrayNode arrayOf(List<ObjectNode> items) {
        ArrayNode array = Json.arr();
        items.forEach(array::add);
        return array;
    }

    /** {@code Math.min(1, Math.max(0, v))}——NaN 原样透传（{@code JSON.stringify} 会写成 null）。 */
    private static double clamp01(double value) {
        return Math.min(1d, Math.max(0d, value));
    }

    private static String typeOf(ObjectNode entity) {
        return orEmpty(entity.get("type"));
    }

    /** {@code e.fields.menu}，只在它是<b>非空字符串</b>时返回（Node 到处写 {@code typeof m !== 'string'}）。 */
    private static String menuOf(JsonNode entity) {
        JsonNode fields = entity == null ? null : entity.get("fields");
        JsonNode menu = fields == null ? null : fields.get("menu");
        return menu != null && menu.isTextual() && !menu.textValue().isEmpty() ? menu.textValue() : null;
    }

    // ══════════════════════════ 名称归一与类型容错 ══════════════════════════

    /**
     * JS: {@code _normalizeEntityName(raw)}——全角 → 半角 + 去括号后缀 + 折叠空白 + 去尾标点 + 小写。
     *
     * <p>⚠ 四步之间各有一次 {@code trim()}，而<b>尾标点正则跑在 trim 之后</b>：
     * {@code '甲、\n'} 的换行先被剥掉，「、」才落到串尾被剥；而 {@code '甲、\u0085'} 的 NEL
     * <b>不在</b> JS 的 trim 集里 ⇒ 它留在末尾 ⇒ {@code $} 匹配不上「、」⇒ 不剥。
     * Java 侧的 {@code $} 会认「末尾行终止符之前」（行终止符集含 NEL）⇒ 必须写 {@code \z}。
     */
    public String normalizeEntityName(JsonNode raw) {
        return normalizeEntityName(raw == null || raw.isNull() || raw.isMissingNode() ? "" : jsStr(raw));
    }

    public String normalizeEntityName(String raw) {
        String source = raw == null ? "" : raw;
        StringBuilder folded = new StringBuilder(source.length());
        for (int index = 0; index < source.length(); index += 1) {
            char character = source.charAt(index);
            if (character == 0x3000) {
                folded.append(' ');
                continue;
            }
            if (character >= 0xff01 && character <= 0xff5e) {
                folded.append((char) (character - 0xfee0));
                continue;
            }
            folded.append(character);
        }
        String text = PAREN_SUFFIX.matcher(folded.toString()).replaceAll("");
        text = JsonValues.jsTrim(text);
        text = JS_SPACES_RUN.matcher(text).replaceAll(" ");
        text = JsonValues.jsTrim(text);
        text = TRAILING_PUNCT.matcher(text).replaceAll("");
        return JsonValues.jsTrim(text).toLowerCase(Locale.ROOT);
    }

    /** JS: {@code _stripCommonSuffix(name)}——去常见后缀后再比（{@code 手机银行} vs {@code 手机银行App}）。 */
    public String stripCommonSuffix(String name) {
        return JsonValues.jsTrim(COMMON_SUFFIX.matcher(name).replaceAll(""));
    }

    /**
     * JS: {@code _matchType(raw, typeMap)}——精确 → 忽略大小写 → 去分隔符后忽略大小写；
     * 都不中返回 {@code null}（由调用方丢弃并计数，<b>不静默塞默认类型</b>）。
     */
    public String matchType(JsonNode raw, ObjectNode typeMap) {
        if (raw == null || raw.isNull() || raw.isMissingNode()) {
            return null;
        }
        String text = JsonValues.jsTrim(jsStr(raw));
        if (typeMap.has(text)) {
            return text;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        List<String> keys = fieldNames(typeMap);
        for (String key : keys) {
            if (key.toLowerCase(Locale.ROOT).equals(lower)) {
                return key;
            }
        }
        String compact = MATCH_TYPE_SEP.matcher(lower).replaceAll("");
        for (String key : keys) {
            if (MATCH_TYPE_SEP.matcher(key.toLowerCase(Locale.ROOT)).replaceAll("").equals(compact)) {
                return key;
            }
        }
        return null;
    }

    // ══════════════════════════ 条目归一与截断抢救 ══════════════════════════

    /**
     * JS: {@code _coerceEntity(e, batch)}——type 容错匹配命中则归一，不中返回 {@code null}。
     *
     * <p>键序固定 {@code name, type, description, sourceDoc, sourceChunk, confidence[, fields]}；
     * {@code fields} 只在 {@code menu} 里<b>非首位</b>出现 {@code >} 且切出 ≥2 段时才追加。
     */
    public ObjectNode coerceEntity(JsonNode item, List<JsonNode> batch) {
        String entityType = matchType(truthy(item) ? item.get("type") : item, entityTypes);
        if (entityType == null) {
            return null;
        }
        ObjectNode entity = Json.obj();
        entity.put("name", JsonValues.jsTrim(orEmpty(item.get("name"))));
        entity.put("type", entityType);
        entity.put("description", slice(orEmpty(item.get("description")), DESCRIPTION_LIMIT));
        entity.put("sourceDoc", sourceDocOf(item, batch));
        entity.put("sourceChunk", "");
        Json.putNumber(entity, "confidence", clamp01(numOr(item.get("confidence"), 0.7d)));
        // 菜单路径透传：LLM 照抄行内「菜单路径」列（A>B>C），比确定性名称匹配召回更高
        String menu = slice(JsonValues.jsTrim(orEmpty(item.get("menu"))), MENU_LIMIT);
        if (menu.indexOf('>') > 0) {
            List<String> segments = splitGtSegments(menu);
            if (segments.size() >= 2) {
                ObjectNode fields = Json.obj();
                fields.put("menu", String.join(">", segments));
                ArrayNode scopeIn = Json.arr();
                int take = Math.min(Math.max(1, segments.size() - 1), SCOPE_IN_LIMIT);
                for (int index = 0; index < take; index += 1) {
                    scopeIn.add(segments.get(index));
                }
                fields.set("scope_in", scopeIn);
                entity.set("fields", fields);
            }
        }
        return entity;
    }

    /** JS: {@code _coerceRelation(r, batch)}。键序 {@code source, type, target, sourceDoc, confidence}。 */
    public ObjectNode coerceRelation(JsonNode item, List<JsonNode> batch) {
        String relationType = matchType(truthy(item) ? item.get("type") : item, relationTypes);
        if (relationType == null) {
            return null;
        }
        ObjectNode relation = Json.obj();
        relation.put("source", JsonValues.jsTrim(orEmpty(item.get("source"))));
        relation.put("type", relationType);
        relation.put("target", JsonValues.jsTrim(orEmpty(item.get("target"))));
        relation.put("sourceDoc", sourceDocOf(item, batch));
        Json.putNumber(relation, "confidence", clamp01(numOr(item.get("confidence"), 0.7d)));
        return relation;
    }

    /** JS: {@code x.sourceDoc || batch[0]?.id || ''}。 */
    private static String sourceDocOf(JsonNode item, List<JsonNode> batch) {
        JsonNode explicit = item.get("sourceDoc");
        if (truthy(explicit)) {
            return jsStr(explicit);
        }
        JsonNode head = batch == null || batch.isEmpty() ? null : batch.get(0);
        JsonNode id = head == null || head.isNull() || head.isMissingNode() ? null : head.get("id");
        return truthy(id) ? jsStr(id) : "";
    }

    /**
     * JS: {@code _salvageObjects(jsonStr, typeKey)}——字符串感知扫描（{@code inStr} / {@code esc} 状态机），
     * 从截断 JSON 里收集已完整闭合的直接子对象。
     *
     * <p>深度语义：根对象 1 层不计，子对象在 2→1 闭合时回收；{@code typeKey} 决定形状过滤
     * （{@code entities} → 含 {@code name}；{@code relations} → 含 {@code source} + {@code target}）。
     * 于是<b>嵌套对象不会被单独回收</b>（{@code fields:{menu:…}} 属于父对象的一部分）。
     */
    public List<ObjectNode> salvageObjects(String jsonStr, String typeKey) {
        String source = jsonStr == null ? "" : jsonStr;
        List<ObjectNode> results = new ArrayList<>();
        boolean inString = false;
        boolean escaped = false;
        int depth = 0;
        int start = -1;
        for (int index = 0; index < source.length(); index += 1) {
            char character = source.charAt(index);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (character == '\\') {
                    escaped = true;
                } else if (character == '"') {
                    inString = false;
                }
                continue;
            }
            if (character == '"') {
                inString = true;
                continue;
            }
            if (character == '{') {
                if (depth == 1) {
                    start = index;
                }
                depth += 1;
            } else if (character == '}') {
                if (depth < 2) {
                    depth = Math.max(0, depth - 1);
                    continue;
                }
                depth -= 1;
                if (depth == 1 && start >= 0) {
                    try {
                        JsonNode parsed = Json.parseStrict(source.substring(start, index + 1));
                        if (JsonValues.isObject(parsed)) {
                            results.add((ObjectNode) parsed);
                        }
                    } catch (RuntimeException error) {
                        // 半截对象丢弃
                    }
                    start = -1;
                }
            }
        }
        boolean relations = "relations".equals(typeKey);
        List<ObjectNode> shaped = new ArrayList<>();
        for (ObjectNode candidate : results) {
            boolean ok = relations
                    ? candidate.get("source") != null && candidate.get("source").isTextual()
                        && candidate.get("target") != null && candidate.get("target").isTextual()
                    : candidate.get("name") != null && candidate.get("name").isTextual();
            if (ok) {
                shaped.add(candidate);
            }
        }
        return shaped;
    }

    // ══════════════════════════ 回包解析 ══════════════════════════

    /**
     * JS: {@code _parseExtractionResult(llmOutput, batch)}。
     *
     * <p>三条出口，键序各不相同：
     * <ul>
     *   <li>正常：{@code {entities, relations, discardedTypeItems}}；</li>
     *   <li>截断抢救成功：{@code {entities, relations, discardedTypeItems:0, salvaged:true}}；</li>
     *   <li>彻底失败：{@code {entities:[], relations:[], discardedTypeItems:0, parseError}}
     *       ——{@code parseError} 这个标记让可续跑通道把该块记进 {@code failedDocs}
     *       （不写 checkpoint、续跑重试），而不是当「成功的空结果」缓存 7 天。</li>
     * </ul>
     *
     * <p>{@code discardedTypeItems} <b>只计类型不匹配</b>；名字长度过滤（{@code <=1} 或 {@code >=100}）
     * 与自环 / 空端点过滤都不计入（与 9-28 口径一致）。
     *
     * <p>⚠ {@code parseError} 的正文含 V8 的 {@code SyntaxError} 文案，随引擎版本漂移 ⇒
     * 对拍时两侧都擦成 {@code <syntax>}（台账 #166 / #175 的既定口径）。
     */
    public ObjectNode parseExtractionResult(String llmOutput, List<JsonNode> batch) {
        String output = llmOutput == null ? "" : llmOutput;
        // 先剥壳取 JSON 串（纯字符串操作不会抛错）；解析失败时 catch 用同一串做截断抢救
        String jsonStr = output;
        Matcher fenced = FENCED_JSON.matcher(output);
        if (fenced.find()) {
            jsonStr = JsonValues.jsTrim(fenced.group(1));
        }
        int startIdx = jsonStr.indexOf('{');
        int endIdx = jsonStr.lastIndexOf('}');
        if (startIdx >= 0 && endIdx > startIdx) {
            jsonStr = jsonStr.substring(startIdx, endIdx + 1);
        }
        try {
            JsonNode parsed = Json.parseStrict(jsonStr);
            if (parsed == null || parsed.isNull() || parsed.isMissingNode()) {
                // Node: `parsed.entities` 在 parsed 为 null 时抛 TypeError ⇒ 落到抢救分支
                throw new IllegalArgumentException("Cannot read properties of null (reading 'entities')");
            }
            List<JsonNode> rawEntities = arrayOrTypeError(parsed.get("entities"));
            List<JsonNode> rawRelations = arrayOrTypeError(parsed.get("relations"));
            List<ObjectNode> coercedEntities = new ArrayList<>();
            for (JsonNode item : rawEntities) {
                coercedEntities.add(coerceEntity(item, batch));
            }
            List<ObjectNode> coercedRelations = new ArrayList<>();
            for (JsonNode item : rawRelations) {
                coercedRelations.add(coerceRelation(item, batch));
            }
            int discarded = 0;
            for (ObjectNode item : coercedEntities) {
                if (item == null) {
                    discarded += 1;
                }
            }
            for (ObjectNode item : coercedRelations) {
                if (item == null) {
                    discarded += 1;
                }
            }
            ObjectNode result = Json.obj();
            result.set("entities", arrayOf(filterEntities(coercedEntities)));
            result.set("relations", arrayOf(filterRelations(coercedRelations)));
            result.put("discardedTypeItems", discarded);
            return result;
        } catch (RuntimeException error) {
            // 截断抢救（9-28 0 实体事故防线）：max_tokens 掐断输出时，已完整闭合的对象仍可回收
            List<ObjectNode> salvagedEntities = new ArrayList<>();
            for (ObjectNode item : salvageObjects(jsonStr, "entities")) {
                salvagedEntities.add(coerceEntity(item, batch));
            }
            List<ObjectNode> salvagedRelations = new ArrayList<>();
            for (ObjectNode item : salvageObjects(jsonStr, "relations")) {
                salvagedRelations.add(coerceRelation(item, batch));
            }
            List<ObjectNode> keptEntities = filterEntities(salvagedEntities);
            List<ObjectNode> keptRelations = filterRelations(salvagedRelations);
            if (!keptEntities.isEmpty() || !keptRelations.isEmpty()) {
                logger.warn("LLM 输出 JSON 截断，已抢救解析", AppLog.fields()
                        .put("entities", keptEntities.size())
                        .put("relations", keptRelations.size())
                        .build());
                ObjectNode result = Json.obj();
                result.set("entities", arrayOf(keptEntities));
                result.set("relations", arrayOf(keptRelations));
                result.put("discardedTypeItems", 0);
                result.put("salvaged", true);
                return result;
            }
            String message = error.getMessage() == null ? error.toString() : error.getMessage();
            logger.error("LLM 输出解析失败", AppLog.fields()
                    .put("outputLength", output == null ? 0 : output.length())
                    .put("outputSnippet", slice(output, 200))
                    .error("error", error)
                    .build());
            ObjectNode result = Json.obj();
            result.set("entities", Json.arr());
            result.set("relations", Json.arr());
            result.put("discardedTypeItems", 0);
            // ⚠ slice 只作用于 `String(e.message)`，不含前面那段固定前缀
            result.put("parseError", "LLM 输出无法解析为实体 JSON: " + slice(message, 180));
            return result;
        }
    }

    /**
     * JS: {@code (parsed.entities || [])} ——假值回落空数组，<b>真值但不是数组</b>时
     * {@code .map} 是 undefined ⇒ TypeError ⇒ 落到抢救分支（不能静默当空数组）。
     */
    private static List<JsonNode> arrayOrTypeError(JsonNode value) {
        if (!truthy(value)) {
            return new ArrayList<>();
        }
        if (!value.isArray()) {
            throw new IllegalArgumentException("parsed.entities.map is not a function");
        }
        List<JsonNode> items = new ArrayList<>();
        value.forEach(items::add);
        return items;
    }

    /** {@code e && e.name.length > 1 && e.name.length < 100}。 */
    private static List<ObjectNode> filterEntities(List<ObjectNode> coerced) {
        List<ObjectNode> kept = new ArrayList<>();
        for (ObjectNode entity : coerced) {
            if (entity == null) {
                continue;
            }
            int length = entity.path("name").isTextual() ? entity.path("name").textValue().length() : -1;
            if (length > 1 && length < 100) {
                kept.add(entity);
            }
        }
        return kept;
    }

    /** {@code r && r.source.length > 1 && r.target.length > 1 && r.source !== r.target}。 */
    private static List<ObjectNode> filterRelations(List<ObjectNode> coerced) {
        List<ObjectNode> kept = new ArrayList<>();
        for (ObjectNode relation : coerced) {
            if (relation == null) {
                continue;
            }
            JsonNode source = relation.get("source");
            JsonNode target = relation.get("target");
            int sourceLength = source != null && source.isTextual() ? source.textValue().length() : -1;
            int targetLength = target != null && target.isTextual() ? target.textValue().length() : -1;
            if (sourceLength > 1 && targetLength > 1 && !jsStrictEquals(source, target)) {
                kept.add(relation);
            }
        }
        return kept;
    }

    // ══════════════════════════ prompt 组装 ══════════════════════════

    /** JS: {@code _extractionSystemPrompt()}——常量，与资产 schema 无关。 */
    public String extractionSystemPrompt() {
        return "你是知识图谱抽取引擎。只输出严格合法的 JSON，不要输出任何解释或额外文字；"
                + "实体与关系的 type 必须逐字取自用户消息给出的类型清单，无法确定类型的条目宁可不抽，不得猜测近似类型；"
                + "原文中没有依据的实体和关系一律不输出。";
    }

    /**
     * JS: {@code _buildExtractionPrompt(batch, isGlean, contextEntities)}。
     *
     * <p>四处上限是<b>静默</b>的：单块内容截到 {@value #PROMPT_CONTENT_LIMIT} 字符
     * （所以 {@code ExtractChunker} 的块长必须 ≤ 它，超限部分直接丢）、上下文实体清单最多
     * {@value #CONTEXT_ENTITY_LIMIT} 行、{@code menu} {@value #MENU_LIMIT} 字符、
     * {@code description} {@value #DESCRIPTION_LIMIT} 字符。
     *
     * <p>⚠ 循环条件是 {@code i < contextEntities.length && lines.length < 50}——
     * 计数的是<b>已产出的行数</b>，所以重复项（{@code seen} 命中而 {@code continue}）
     * <b>不占额度</b>，60 个实体里若有 20 个重复，仍能凑满 50 行。
     */
    public String buildExtractionPrompt(List<JsonNode> batch, boolean isGlean, JsonNode contextEntities) {
        List<String> docBlocks = new ArrayList<>();
        int index = 0;
        for (JsonNode item : batch) {
            index += 1;
            docBlocks.add("--- Document " + index + " (" + jsStr(item.get("id")) + "): "
                    + jsStr(item.get("title")) + " ---\n"
                    + slice(jsStr(item.get("content")), PROMPT_CONTENT_LIMIT));
        }
        String docsText = String.join("\n\n", docBlocks);

        List<String> entityTypeLines = new ArrayList<>();
        for (String type : fieldNames(entityTypes)) {
            JsonNode def = entityTypes.get(type);
            entityTypeLines.add("- " + type + ": " + jsStr(def.get("desc"))
                    + " (例: " + jsStr(def.get("examples")) + ")");
        }
        String entityTypesDesc = String.join("\n", entityTypeLines);

        List<String> relationTypeLines = new ArrayList<>();
        for (String type : fieldNames(relationTypes)) {
            JsonNode def = relationTypes.get(type);
            relationTypeLines.add("- " + type + ": " + jsStr(def.get("desc"))
                    + " (例: " + jsStr(def.get("example")) + ")");
        }
        String relationTypesDesc = String.join("\n", relationTypeLines);

        String gleanHint = isGlean
                ? "\n这是第二次扫描，请重点关注第一次可能遗漏的次要实体和隐含关系。仍然必须以原文为直接依据："
                    + "原文（含表格列值）中没有明确出现的实体和路径禁止推断或编造。"
                : "";

        // 全局上下文：注入已抽取实体列表，促使 LLM 在不同块间使用一致命名
        String contextHint = "";
        if (contextEntities != null && contextEntities.isArray() && contextEntities.size() > 0) {
            Set<String> seen = new LinkedHashSet<>();
            List<String> lines = new ArrayList<>();
            for (int cursor = 0; cursor < contextEntities.size() && lines.size() < CONTEXT_ENTITY_LIMIT;
                    cursor += 1) {
                JsonNode entity = contextEntities.get(cursor);
                String key = orEmpty(entity == null ? null : entity.get("name")) + "::"
                        + orEmpty(entity == null ? null : entity.get("type"));
                if (seen.contains(key)) {
                    continue;
                }
                seen.add(key);
                lines.add("  - " + jsStr(entity.get("name")) + " (" + jsStr(entity.get("type")) + ")");
            }
            contextHint = "\n\n注意：以下实体已从前序段落中抽取。如果当前段落中出现相同实体，请使用相同的名称和类型，"
                    + "避免重复抽取不同写法的同一实体：\n" + String.join("\n", lines) + "\n";
        }

        return "从以下文档内容中抽取实体和关系。实体类型、关系类型以下方清单为准，type 必须逐字取自清单；"
                + "无法从原文确定类型的条目宁可不抽，不得猜测。"
                + "关系类型描述中括号内标注了允许的源→目标节点类型组合，必须严格遵守"
                + "（如标注 LEAF 不可作为 has_child 的源）。"
                + "ROOT 类型至多输出一个，且仅当实体是整个文档所述知识域本身的根概念时才使用；"
                + "文档中的顶级菜单、板块、功能组一律用 CATEGORY，禁止仅因出现在块开头就把菜单标注为 ROOT。"
                + "文档标题、文件名、Sheet 名不是实体，禁止将其抽取为节点；子节点应挂到其真实上级"
                + "（如「菜单路径」列的父级），禁止统一挂到文档名/知识库名节点。"
                + "表格类文档的实体名必须逐字取自表格列值（如「功能名称」列的原文），"
                + "禁止根据描述、关键词、关联问题等文字推断、归纳或合成表格中不存在的功能名。"
                + "menu 键必须逐字照抄表格「菜单路径」列的原文（形如 A>B>C）；该行无路径值时省略 menu 键，"
                + "禁止根据功能语义自行组织、补全或推断路径。"
                + "每个抽取出的实体都必须至少参与一条关系（有明确的父级或关联），不允许输出孤立实体。"
                + "表格行的实体应顺带输出该行的菜单路径到 menu 键（形如 A>B>C，照抄原文，无则省略该键）。"
                + gleanHint + contextHint + "\n\n"
                + "实体类型:\n" + entityTypesDesc + "\n\n"
                + "关系类型:\n" + relationTypesDesc + "\n\n"
                + "文档内容:\n" + docsText + "\n\n"
                + "请严格按以下 JSON 格式输出（不要输出其他内容）:\n"
                + "{\n"
                + "  \"entities\": [\n"
                + "    {\"name\": \"实体名称\", \"type\": \"" + String.join("|", fieldNames(entityTypes))
                + "\", \"description\": \"一句话描述\", \"menu\": \"菜单路径列原文（形如 A>B>C，无则省略）\", "
                + "\"sourceDoc\": \"文档ID\", \"confidence\": 0.9}\n"
                + "  ],\n"
                + "  \"relations\": [\n"
                + "    {\"source\": \"源实体名称\", \"type\": \"" + String.join("|", fieldNames(relationTypes))
                + "\", \"target\": \"目标实体名称\", \"sourceDoc\": \"文档ID\", \"confidence\": 0.8}\n"
                + "  ]\n"
                + "}";
    }

    // ══════════════════════════ 实体消解与冲突归约 ══════════════════════════

    /**
     * JS: {@code _resolveEntities(entities)}——主索引（归一名 + type）精确合并，
     * 副索引（去后缀基名 + type，基名 ≥4 字符才启用）模糊合并。
     *
     * <p>⚠ 返回的数组里装的是<b>入参里的同一批对象引用</b>（不是副本），
     * 所以 {@code _mergeEntity} 的就地改写会同时反映在调用方手里的那个数组上。
     * golden 的 {@code result.entities} 记的就是这份后置状态。
     *
     * <p>⚠ 见类注释里那条 {@code e.name.length > existE.name} 的「数字 &gt; 字符串」怪癖（#186）。
     */
    public List<ObjectNode> resolveEntities(List<ObjectNode> entities) {
        List<ObjectNode> resolved = new ArrayList<>();
        Map<String, Integer> seen = new HashMap<>();
        Map<String, Integer> baseSeen = new HashMap<>();
        for (ObjectNode entity : entities) {
            String type = typeOf(entity);
            String normalized = normalizeEntityName(entity.get("name"));
            String normKey = normalized + "::" + type;
            String baseName = stripCommonSuffix(normalized);
            String baseKey = baseName + "::" + type;

            // 1. 精确归一化匹配
            if (seen.containsKey(normKey)) {
                mergeEntity(resolved.get(seen.get(normKey)), entity);
                continue;
            }
            // 2. 去后缀模糊匹配（基名 ≥4 字符时才启用，避免短名误合并）
            if (!baseName.isEmpty() && baseName.length() >= 4 && baseSeen.containsKey(baseKey)) {
                int existIdx = baseSeen.get(baseKey);
                ObjectNode existing = resolved.get(existIdx);
                // Node: `if (e.name.length > existE.name)` —— 右侧是**字符串**，ToNumber 得 NaN ⇒ 恒为假。
                // 唯一能为真的形状是既有实体的原始名恰好是纯数字串（'0004' → 4）。照抄不修（#186）。
                JsonNode incomingName = entity.get("name");
                double rhs = JsonValues.jsNumber(TextNode.valueOf(jsStr(existing.get("name"))));
                double lhs = jsLength(incomingName);
                if (!Double.isNaN(rhs) && !Double.isNaN(lhs) && lhs > rhs) {
                    existing.set("name", incomingName);
                }
                mergeEntity(existing, entity);
                // 也建立精确索引，后续同名直接命中
                seen.put(normKey, existIdx);
                continue;
            }
            // 3. 新实体
            seen.put(normKey, resolved.size());
            if (!baseName.isEmpty() && baseName.length() >= 4) {
                baseSeen.put(baseKey, resolved.size());
            }
            resolved.add(entity);
        }
        return resolved;
    }

    /**
     * JS: {@code _mergeEntity(existing, incoming)}——保留更高置信度、追加来源、字段只补空缺。
     *
     * <p>⚠ {@code existing.sourceDoc.indexOf(incoming.sourceDoc)} 是<b>子串</b>判定而不是列表判定：
     * 已有 {@code 'd1, d2'} 时再来一个 {@code 'd1'} 不会重复追加，但来个 {@code '1, d'} 也不会。
     * 这是 Node 的既有口径，照抄。
     */
    public void mergeEntity(ObjectNode existing, ObjectNode incoming) {
        double incomingConfidence = jsNum(incoming.get("confidence"));
        double existingConfidence = jsNum(existing.get("confidence"));
        if (incomingConfidence > existingConfidence) {
            existing.set("confidence", incoming.get("confidence"));
            JsonNode incomingDescription = incoming.get("description");
            double incomingLength = jsLength(incomingDescription);
            JsonNode existingDescription = truthy(existing.get("description"))
                    ? existing.get("description")
                    : TextNode.valueOf("");
            double existingLength = jsLength(existingDescription);
            if (truthy(incomingDescription) && !Double.isNaN(incomingLength) && incomingLength > existingLength) {
                existing.set("description", incomingDescription);
            }
        }
        JsonNode incomingSourceDoc = incoming.get("sourceDoc");
        if (truthy(incomingSourceDoc)
                && jsStr(existing.get("sourceDoc")).indexOf(jsStr(incomingSourceDoc)) < 0) {
            existing.put("sourceDoc", jsStr(existing.get("sourceDoc")) + ", " + jsStr(incomingSourceDoc));
        }
        // 字段合并（menu/scope_in 等）：不覆盖已有值，只补空缺
        JsonNode incomingFields = incoming.get("fields");
        if (truthy(incomingFields)) {
            ObjectNode existingFields;
            if (truthy(existing.get("fields")) && JsonValues.isObject(existing.get("fields"))) {
                existingFields = (ObjectNode) existing.get("fields");
            } else {
                existingFields = Json.obj();
                existing.set("fields", existingFields);
            }
            for (String key : fieldNames(incomingFields)) {
                JsonNode current = existingFields.get(key);
                boolean blank = current == null || current.isNull() || current.isMissingNode()
                        || (current.isTextual() && current.textValue().isEmpty())
                        || (current.isArray() && current.size() == 0);
                if (blank) {
                    existingFields.set(key, incomingFields.get(key));
                }
            }
        }
    }

    /**
     * JS: {@code _detectAndResolveConflicts(entities, relations)}——同名不同类型只留置信度最高者，
     * 关系按 {@code src::tgt::type}（<b>全小写</b>）去重并把置信度取高。
     *
     * <p>⚠ 只留一个类型不是为了「干净」：保留多个类型会在下游按名字组装时分裂成双节点
     * （{@code id = type:hash(name)}），边只挂其中一个副本 ⇒ 另一个必然游离。
     *
     * <p>⚠ 去重键的三段顺序与 {@code _discoverCrossChunkRelations} 的
     * {@code src::type::tgt} <b>不同</b>，两套口径都照抄（见类注释）。
     */
    public ObjectNode detectAndResolveConflicts(List<ObjectNode> entities, List<ObjectNode> relations) {
        Map<String, List<ObjectNode>> byNormName = new LinkedHashMap<>();
        for (ObjectNode entity : entities) {
            String norm = normalizeEntityName(entity.get("name"));
            byNormName.computeIfAbsent(norm, key -> new ArrayList<>()).add(entity);
        }
        Set<ObjectNode> entityKeep = Collections.newSetFromMap(new IdentityHashMap<>());
        for (String norm : jsKeys(byNormName)) {
            List<ObjectNode> group = byNormName.get(norm);
            if (group.size() <= 1) {
                entityKeep.addAll(group);
                continue;
            }
            ObjectNode best = null;
            for (ObjectNode entity : group) {
                double confidence = numOr(entity.get("confidence"), 0d);
                if (best == null || confidence > numOr(best.get("confidence"), 0d)) {
                    best = entity;
                }
            }
            entityKeep.add(best);
        }
        List<ObjectNode> cleanEntities = new ArrayList<>();
        for (ObjectNode entity : entities) {
            if (entityKeep.contains(entity)) {
                cleanEntities.add(entity);
            }
        }

        Map<String, ObjectNode> seenRel = new LinkedHashMap<>();
        List<ObjectNode> cleanRelations = new ArrayList<>();
        for (ObjectNode relation : relations) {
            String source = orEmpty(relation.get("source")).toLowerCase(Locale.ROOT);
            String target = orEmpty(relation.get("target")).toLowerCase(Locale.ROOT);
            String type = orEmpty(relation.get("type")).toLowerCase(Locale.ROOT);
            String key = source + "::" + target + "::" + type;
            ObjectNode existing = seenRel.get(key);
            if (existing != null) {
                if (numOr(relation.get("confidence"), 0d) > numOr(existing.get("confidence"), 0d)) {
                    existing.set("confidence", relation.get("confidence"));
                }
                continue;
            }
            seenRel.put(key, relation);
            cleanRelations.add(relation);
        }

        ObjectNode result = Json.obj();
        result.set("entities", arrayOf(cleanEntities));
        result.set("relations", arrayOf(cleanRelations));
        return result;
    }

    // ══════════════════════════ 改名与类型守卫 ══════════════════════════

    /**
     * JS: {@code _normalizeMergedNames(entities, relations)}——LLM（尤其 gleaning）偶发把同一批
     * 功能的多个名字拼进一个实体名（{@code A/B/C/D} 与 {@code A/B C/D} 是同一组功能的不同分隔写法）。
     * 剥离分隔符后同型同名 ⇒ 统一到「字段最全者」的名字，关系端点同步重写。
     *
     * <p>⚠ 评分只看两件事：{@code fields.menu} 有值记 2 分、{@code fields.scope_in} 非空记 1 分。
     * 严格大于才换人 ⇒ <b>并列时取组内第一个</b>。
     *
     * @return 传入的那个 {@code relations}（就地改写后原样返回，不是副本）
     */
    public List<ObjectNode> normalizeMergedNames(List<ObjectNode> entities, List<ObjectNode> relations) {
        Map<String, List<Integer>> groups = new LinkedHashMap<>();
        for (int index = 0; index < entities.size(); index += 1) {
            ObjectNode entity = entities.get(index);
            if (entity == null || !truthy(entity.get("name"))) {
                continue;
            }
            String key = typeOf(entity) + "::" + MERGED_NAME_SEP.matcher(orEmpty(entity.get("name"))).replaceAll("");
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(index);
        }
        Map<String, String> rename = new LinkedHashMap<>();
        for (String key : jsKeys(groups)) {
            List<Integer> idxs = groups.get(key);
            if (idxs.size() < 2) {
                continue;
            }
            int canonIdx = idxs.get(0);
            for (int index : idxs) {
                if (fieldScore(entities.get(index)) > fieldScore(entities.get(canonIdx))) {
                    canonIdx = index;
                }
            }
            String canonName = jsStr(entities.get(canonIdx).get("name"));
            for (int index : idxs) {
                String name = jsStr(entities.get(index).get("name"));
                if (index != canonIdx && !name.equals(canonName)) {
                    rename.put(name, canonName);
                }
            }
        }
        int renamed = rename.size();
        if (renamed == 0) {
            return relations;
        }
        for (ObjectNode entity : entities) {
            if (entity == null || !truthy(entity.get("name"))) {
                continue;
            }
            String mapped = rename.get(jsStr(entity.get("name")));
            if (mapped != null && !mapped.isEmpty()) {
                entity.put("name", mapped);
            }
        }
        for (ObjectNode relation : relations) {
            if (relation == null) {
                continue;
            }
            if (truthy(relation.get("source"))) {
                String mapped = rename.get(jsStr(relation.get("source")));
                if (mapped != null && !mapped.isEmpty()) {
                    relation.put("source", mapped);
                }
            }
            if (truthy(relation.get("target"))) {
                String mapped = rename.get(jsStr(relation.get("target")));
                if (mapped != null && !mapped.isEmpty()) {
                    relation.put("target", mapped);
                }
            }
        }
        logger.debug("合并名归一", AppLog.fields().put("renamed", renamed).build());
        return relations;
    }

    /** {@code (f.menu ? 2 : 0) + (f.scope_in && f.scope_in.length ? 1 : 0)}。 */
    private static int fieldScore(ObjectNode entity) {
        JsonNode fields = entity == null ? null : entity.get("fields");
        JsonNode effective = truthy(fields) ? fields : Json.obj();
        int score = truthy(effective.get("menu")) ? 2 : 0;
        JsonNode scopeIn = effective.get("scope_in");
        if (truthy(scopeIn)) {
            double length = jsLength(scopeIn);
            if (!Double.isNaN(length) && length > 0) {
                score += 1;
            }
        }
        return score;
    }

    /**
     * JS: {@code _repairMojibakeNames(entities, relations, docs)}——LLM 输出偶发编码损坏
     * （名字含 U+FFFD 替换符），导致名字与菜单路径失配 ⇒ 路径补边 / 字段填充 / 孤儿修复
     * 全部按名匹配失败（zero 关系 + scope_in 空）。
     *
     * <p>恢复优先级：① {@code menu} 末段（同尾段即同功能）；② 源文本通配匹配
     * （连续 U+FFFD 段按 <b>1→6 个非分隔字符逐级试探</b>，最短优先，全文<b>唯一</b>命中才恢复）。
     * 均无据可依的保留原名，交由 ROOT 兜底挂靠善后。
     *
     * <p>⚠ ①里的 {@code menu.split('>')} <b>不做</b> {@code filter(Boolean)}（与其它三处不同），
     * 所以 {@code 'a>'} 的末段是空串 ⇒ {@code tail} 为假 ⇒ 落到②。
     *
     * <p>⚠ ②的通配否定类是 {@code [^\s\n,>，。；;、|]}，其中 {@code \s} 是 <b>JS 的宽空白集</b>
     * ⇒ Java 侧必须用 {@link #JS_SPACE} 显式列出，否则 NBSP / U+3000 会被当成合法填充字符。
     *
     * @return 传入的那个 {@code relations}（端点就地重写后原样返回）
     */
    public List<ObjectNode> repairMojibakeNames(List<ObjectNode> entities, List<ObjectNode> relations,
                                                List<JsonNode> docs) {
        int renamed = 0;
        Map<String, String> map = new LinkedHashMap<>();
        StringBuilder allText = new StringBuilder();
        if (docs != null) {
            for (JsonNode item : docs) {
                if (item != null && truthy(item.get("content"))) {
                    allText.append(jsStr(item.get("content"))).append('\n');
                }
            }
        }
        String text = allText.toString();
        for (ObjectNode entity : entities) {
            if (entity == null || !truthy(entity.get("name"))) {
                continue;
            }
            String oldName = jsStr(entity.get("name"));
            if (oldName.indexOf(REPLACEMENT_CHAR) < 0) {
                continue;
            }
            // ① menu 末段恢复
            String menu = menuOf(entity);
            if (menu != null) {
                List<String> segments = splitGt(menu);
                String tail = JsonValues.jsTrim(segments.get(segments.size() - 1));
                if (!tail.isEmpty() && tail.indexOf(REPLACEMENT_CHAR) < 0) {
                    map.put(oldName, tail);
                    entity.put("name", tail);
                    renamed += 1;
                    continue;
                }
            }
            // ② 源文本通配匹配（无 menu）：全文命中唯一且不含乱码才恢复
            if (!text.isEmpty()) {
                String base = REGEX_META.matcher(oldName).replaceAll("\\\\$0");
                for (int length = 1; length <= 6; length += 1) {
                    String pattern = replaceReplacementRuns(base, length);
                    try {
                        Matcher matcher = Pattern.compile(pattern).matcher(text);
                        Set<String> unique = new LinkedHashSet<>();
                        while (matcher.find()) {
                            unique.add(matcher.group());
                        }
                        if (unique.size() == 1) {
                            String only = unique.iterator().next();
                            if (only.indexOf(REPLACEMENT_CHAR) < 0) {
                                map.put(oldName, only);
                                entity.put("name", only);
                                renamed += 1;
                                break;
                            }
                        }
                    } catch (PatternSyntaxException error) {
                        break;
                    }
                }
            }
        }
        if (renamed == 0) {
            return relations;
        }
        for (ObjectNode relation : relations) {
            if (relation == null) {
                continue;
            }
            if (truthy(relation.get("source"))) {
                String mapped = map.get(jsStr(relation.get("source")));
                if (mapped != null && !mapped.isEmpty()) {
                    relation.put("source", mapped);
                }
            }
            if (truthy(relation.get("target"))) {
                String mapped = map.get(jsStr(relation.get("target")));
                if (mapped != null && !mapped.isEmpty()) {
                    relation.put("target", mapped);
                }
            }
        }
        logger.debug("乱码实体重命名", AppLog.fields().put("renamed", renamed).build());
        return relations;
    }

    /** 把转义后名字里的每一段连续 U+FFFD 换成 {@code [^\s\n,>，。；;、|]{length}}（逐字对齐 Node）。 */
    private static String replaceReplacementRuns(String base, int length) {
        StringBuilder out = new StringBuilder();
        int cursor = 0;
        while (cursor < base.length()) {
            char character = base.charAt(cursor);
            if (character == REPLACEMENT_CHAR) {
                int end = cursor;
                while (end < base.length() && base.charAt(end) == REPLACEMENT_CHAR) {
                    end += 1;
                }
                out.append("[^").append(JS_SPACE).append(",>，。；;、|]{").append(length).append('}');
                cursor = end;
                continue;
            }
            out.append(character);
            cursor += 1;
        }
        return out.toString();
    }

    /**
     * JS: {@code _promotePathParents(entities)}——实体名出现在任何实体 {@code menu} 路径的
     * <b>非末段</b> ⇒ 它承担父级职责。若被消解为 LEAF（多 chunk 抽取类型摇摆的随机结果），
     * 其 {@code has_child} 出边会因端点非法被守卫改型成 {@code related_to}（层级丢失）甚至丢弃
     * ⇒ 子孙兜底平铺到 ROOT。路径证据优先于类型摇摆：守卫链之前统一升级为 CATEGORY。
     */
    public List<ObjectNode> promotePathParents(List<ObjectNode> entities) {
        Set<String> parentNames = new LinkedHashSet<>();
        for (ObjectNode entity : entities) {
            String menu = menuOf(entity);
            if (menu == null) {
                continue;
            }
            List<String> segments = splitGt(menu);
            for (int index = 0; index < segments.size() - 1; index += 1) {
                String segment = JsonValues.jsTrim(segments.get(index));
                if (!segment.isEmpty()) {
                    parentNames.add(segment);
                }
            }
        }
        int promoted = 0;
        for (ObjectNode entity : entities) {
            if (entity != null && truthy(entity.get("name")) && "LEAF".equals(orEmpty(entity.get("type")))
                    && parentNames.contains(jsStr(entity.get("name")))) {
                entity.put("type", "CATEGORY");
                promoted += 1;
            }
        }
        if (promoted > 0) {
            logger.debug("路径父级类型升级 LEAF→CATEGORY", AppLog.fields().put("promoted", promoted).build());
        }
        return entities;
    }

    /**
     * JS: {@code _promoteTopLevelDomains(entities)}——{@code menu} 第 2 段（根的直接子节点，
     * 即一级业务条线）在模板声明 DOMAIN 时提升为 DOMAIN。LLM 对纯菜单表只会输出
     * CATEGORY / LEAF，DOMAIN 覆盖数为 0 ⇒ 模板覆盖检查持续扣分。
     *
     * <p>⚠ 两道门禁：路径<b>首段必须是根名</b>（{@code rootTitle} 或某个 ROOT 实体），
     * 否则 LLM 幻觉路径「账户服务&gt;银行卡&gt;余额查询」会把「银行卡」误判成顶级段；
     * 第 2 段含 U+FFFD 同样不具备顶级段证据资格。
     *
     * <p>Node 这个方法<b>没有返回值</b>（就地改 {@code e.type}），Java 侧同样返回 {@code void}。
     */
    public void promoteTopLevelDomains(List<ObjectNode> entities) {
        if (!truthy(entityTypes.get("DOMAIN"))) {
            return;
        }
        Set<String> rootNames = new LinkedHashSet<>();
        if (rootTitle != null) {
            rootNames.add(rootTitle);
        }
        for (ObjectNode entity : entities) {
            if (entity != null && truthy(entity.get("name")) && "ROOT".equals(orEmpty(entity.get("type")))) {
                rootNames.add(jsStr(entity.get("name")));
            }
        }
        Set<String> topSegs = new LinkedHashSet<>();
        for (ObjectNode entity : entities) {
            String menu = menuOf(entity);
            if (menu == null) {
                continue;
            }
            List<String> segments = splitGtSegments(menu);
            if (segments.size() >= 2 && rootNames.contains(segments.get(0))
                    && segments.get(1).indexOf(REPLACEMENT_CHAR) < 0) {
                topSegs.add(segments.get(1));
            }
        }
        int promoted = 0;
        for (ObjectNode entity : entities) {
            if (entity != null && truthy(entity.get("name")) && "CATEGORY".equals(orEmpty(entity.get("type")))
                    && topSegs.contains(jsStr(entity.get("name")))) {
                entity.put("type", "DOMAIN");
                promoted += 1;
            }
        }
        if (promoted > 0) {
            logger.debug("顶级段类型提升 CATEGORY→DOMAIN", AppLog.fields().put("promoted", promoted).build());
        }
    }

    /**
     * JS: {@code _enforceRootUniqueness(entities, relations)}——LLM 分块抽取常把块内顶级菜单
     * 标成 ROOT，多块各出一个，且与模板预置根语义重复。确定性修复：<b>仅保留出边最多的一个</b>
     * （最可信的根概念），其余降级为 CATEGORY。
     *
     * <p>⚠ 排序必须<b>稳定</b>：出边数并列时保留 {@code roots} 里的第一个
     * （{@code Array.prototype.sort} 自 ES2019 起保证稳定，Java 的 {@code List.sort} 同样稳定）。
     *
     * <p>⚠ 比较用的是 {@code e !== keep}（<b>引用</b>不等），不是名字不等——
     * 同名 ROOT 实体是两个对象时，保留的那个不会被降级。
     */
    public List<ObjectNode> enforceRootUniqueness(List<ObjectNode> entities, List<ObjectNode> relations) {
        List<ObjectNode> roots = new ArrayList<>();
        for (ObjectNode entity : entities) {
            if ("ROOT".equals(orEmpty(entity.get("type")))) {
                roots.add(entity);
            }
        }
        if (roots.size() <= 1) {
            return entities;
        }
        Map<String, Integer> outDeg = new LinkedHashMap<>();
        for (ObjectNode relation : relations) {
            outDeg.merge(jsStr(relation.get("source")), 1, Integer::sum);
        }
        List<ObjectNode> ranked = new ArrayList<>(roots);
        ranked.sort((left, right) -> Integer.compare(
                outDeg.getOrDefault(jsStr(right.get("name")), 0),
                outDeg.getOrDefault(jsStr(left.get("name")), 0)));
        ObjectNode keep = ranked.get(0);
        int demoted = 0;
        for (ObjectNode entity : entities) {
            if ("ROOT".equals(orEmpty(entity.get("type"))) && entity != keep) {
                entity.put("type", "CATEGORY");
                demoted += 1;
            }
        }
        logger.debug("ROOT 唯一守卫：多余 ROOT 降级为 CATEGORY", AppLog.fields()
                .put("kept", jsStr(keep.get("name")))
                .put("demoted", demoted)
                .build());
        return entities;
    }

    // ══════════════════════════ 端点守卫与对齐 ══════════════════════════

    /**
     * JS: {@code _enforceRelationEndpoints(entities, relations)}——LLM 产出常违反边类型的端点约束
     * （如 {@code LEAF--has_child-->LEAF}），质检 / 发布会按 schema 拦截且本地无 agent 修复链路。
     * 三步确定性修复：<b>①换向</b>（源 / 目标互换后合法）→ <b>②改型</b>（优先 {@code related_to}，
     * 否则取首个允许该端点组合的类型）→ <b>③丢弃</b>（无任何类型允许该组合）。
     *
     * <p>仅对声明了 {@code source_types} / {@code target_types} 的模板驱动资产生效；
     * 常量定义的知识图谱 schema（{@link #RELATION_TYPES}）没有这两个键 ⇒ 原样透传。
     *
     * <p>⚠ 自环守卫跑在<b>最前面</b>且<b>单独一条日志</b>（在 {@code typeByName} 建好之前），
     * 判定用 {@code String(r.source) !== String(r.target)}——两端都缺时是
     * {@code "undefined" !== "undefined"} ⇒ 假 ⇒ 照样被丢弃。
     *
     * <p>⚠ 换向是<b>原地交换值</b>（{@code r.source} / {@code r.target} 的键位不动），
     * 改型是<b>原地改 {@code r.type}</b>。
     */
    public List<ObjectNode> enforceRelationEndpoints(List<ObjectNode> entities, List<ObjectNode> relations) {
        int loopBefore = relations.size();
        List<ObjectNode> withoutLoops = new ArrayList<>();
        for (ObjectNode relation : relations) {
            if (relation != null && !jsStr(relation.get("source")).equals(jsStr(relation.get("target")))) {
                withoutLoops.add(relation);
            }
        }
        List<ObjectNode> working = withoutLoops;
        if (working.size() != loopBefore) {
            logger.debug("自环边守卫：丢弃 source===target 边",
                    AppLog.fields().put("dropped", loopBefore - working.size()).build());
        }
        Map<String, JsonNode> typeByName = new LinkedHashMap<>();
        for (ObjectNode entity : entities) {
            String norm = normalizeEntityName(entity.get("name"));
            if (!norm.isEmpty() && !truthy(typeByName.get(norm))) {
                typeByName.put(norm, entity.get("type"));
            }
            String raw = jsStr(entity.get("name"));
            if (!truthy(typeByName.get(raw))) {
                typeByName.put(raw, entity.get("type"));
            }
        }
        int swapped = 0;
        int retyped = 0;
        int dropped = 0;
        List<ObjectNode> kept = new ArrayList<>();
        for (ObjectNode relation : working) {
            JsonNode def = relationTypes.get(jsStr(relation.get("type")));
            JsonNode sourceTypes = def == null ? null : def.get("source_types");
            JsonNode targetTypes = def == null ? null : def.get("target_types");
            JsonNode sourceType = typeByName.get(jsStr(relation.get("source")));
            JsonNode targetType = typeByName.get(jsStr(relation.get("target")));
            // 无约束声明或端点实体缺失（后续组装会按名称解析丢弃）→ 原样保留
            if (!truthy(def) || !truthy(sourceTypes) || !(jsLength(sourceTypes) > 0)
                    || !truthy(targetTypes) || !(jsLength(targetTypes) > 0)
                    || !truthy(sourceType) || !truthy(targetType)) {
                kept.add(relation);
                continue;
            }
            boolean sourceOk = jsContains(sourceTypes, sourceType);
            boolean targetOk = jsContains(targetTypes, targetType);
            if (sourceOk && targetOk) {
                kept.add(relation);
                continue;
            }
            // 1) 换向修复
            if (!sourceOk && jsContains(sourceTypes, targetType) && jsContains(targetTypes, sourceType)) {
                JsonNode tmp = relation.get("source");
                relation.set("source", relation.get("target"));
                relation.set("target", tmp);
                swapped += 1;
                kept.add(relation);
                continue;
            }
            // 2) 改型修复：优先 related_to（通用关联），否则取首个允许该端点组合的类型
            List<String> candidates = new ArrayList<>();
            for (String type : fieldNames(relationTypes)) {
                JsonNode candidate = relationTypes.get(type);
                JsonNode candidateSources = candidate == null ? null : candidate.get("source_types");
                JsonNode candidateTargets = candidate == null ? null : candidate.get("target_types");
                if (truthy(candidateSources) && jsLength(candidateSources) > 0
                        && jsContains(candidateSources, sourceType)
                        && truthy(candidateTargets) && jsContains(candidateTargets, targetType)) {
                    candidates.add(type);
                }
            }
            if (!candidates.isEmpty()) {
                relation.put("type", candidates.contains("related_to") ? "related_to" : candidates.get(0));
                retyped += 1;
                kept.add(relation);
                continue;
            }
            dropped += 1;
        }
        if (swapped != 0 || retyped != 0 || dropped != 0) {
            logger.debug("端点约束守卫", AppLog.fields()
                    .put("swapped", swapped).put("retyped", retyped).put("dropped", dropped).build());
        }
        return kept;
    }

    /**
     * JS: {@code _alignRelationEndpoints(entities, relations)}——跨块发现 / 守卫处理后的端点
     * 可能引用不在实体名单里的名字（LLM 幻觉端点、同名合并后的旧名），前端转换按名字查实体
     * 会<b>静默丢边</b>产生游离节点。确定性修复：归一名命中实体的端点<b>重写为实体原名</b>；
     * 两端都对不齐的边在此丢弃，释放出的零关系实体交由随后的路径补边救回。
     *
     * <p>⚠ 原名索引优先于归一名索引（{@code byRaw[r.source] ? r.source : byNorm[...]}）：
     * 实体表里同时有 {@code 账户} 与 {@code 账户（App）} 时，端点写 {@code 账户} 必须保持原样，
     * 不能被归一化重定向到先登记的那个。
     */
    public List<ObjectNode> alignRelationEndpoints(List<ObjectNode> entities, List<ObjectNode> relations) {
        Map<String, JsonNode> byNorm = new LinkedHashMap<>();
        Set<String> byRaw = new LinkedHashSet<>();
        for (ObjectNode entity : entities) {
            if (entity == null || !truthy(entity.get("name"))) {
                continue;
            }
            String norm = normalizeEntityName(entity.get("name"));
            if (!norm.isEmpty() && !truthy(byNorm.get(norm))) {
                byNorm.put(norm, entity.get("name"));
            }
            byRaw.add(jsStr(entity.get("name")));
        }
        int rewritten = 0;
        int dropped = 0;
        List<ObjectNode> kept = new ArrayList<>();
        for (ObjectNode relation : relations) {
            if (relation == null || !truthy(relation.get("source")) || !truthy(relation.get("target"))) {
                dropped += 1;
                continue;
            }
            JsonNode source = byRaw.contains(jsStr(relation.get("source")))
                    ? relation.get("source")
                    : byNorm.get(normalizeEntityName(relation.get("source")));
            JsonNode target = byRaw.contains(jsStr(relation.get("target")))
                    ? relation.get("target")
                    : byNorm.get(normalizeEntityName(relation.get("target")));
            if (!truthy(source) || !truthy(target)) {
                dropped += 1;
                continue;
            }
            if (!jsStrictEquals(source, relation.get("source")) || !jsStrictEquals(target, relation.get("target"))) {
                rewritten += 1;
            }
            relation.set("source", source);
            relation.set("target", target);
            kept.add(relation);
        }
        if (rewritten != 0 || dropped != 0) {
            logger.debug("端点对齐", AppLog.fields()
                    .put("rewritten", rewritten).put("dropped", dropped).build());
        }
        return kept;
    }

    // ══════════════════════════ 路径字段填充与文件名守卫 ══════════════════════════

    /** 一条路径证据：祖先段（显示名）+ 完整 menu。 */
    private record PathHit(List<String> ancestors, String menu) { }

    /**
     * JS: {@code _fillFieldsFromPaths(entities, docs)}——模板的 {@code scope_in}（属于本功能）/
     * {@code menu}（菜单路径）字段可从表格「菜单路径」列<b>确定性推导</b>：实体名命中路径子段时，
     * 用其祖先段填 {@code scope_in}、完整路径填 {@code menu}。
     *
     * <p>四张索引各管一种命中形态：
     * <ul>
     *   <li>{@code best}：归一段名 → <b>祖先链最深</b>的那次出现（层级信息最全）；</li>
     *   <li>{@code joinIdx}：后缀连写（段 i..n-1 连写）与前缀连写（前 k 段连写）两种形态，
     *       覆盖「LLM 把整条路径或中间几段抽成一个名字」；</li>
     *   <li>{@code tops}：路径第一段（顶级菜单）——它没有祖先，{@code scope_in} 用 <b>ROOT 名</b>填；</li>
     *   <li>{@code endPaths}：归一末段名 → 路径 → 祖先链，供<b>源路径权威覆盖</b>用。</li>
     * </ul>
     *
     * <p>⚠ 字段是<b>只填空缺不覆盖</b>：{@code e.fields.scope_in} 已是非空数组的实体整条跳过。
     * 唯一例外是「源路径权威覆盖」那一段，而它也<b>只修明确坏值</b>——
     * {@code menu} 含 U+FFFD（输出编码损坏）或首段不是根名（幻觉路径）。
     * 覆盖时 {@code menu} 与 {@code scope_in} <b>同源重建</b>（坏 menu 对应的 scope_in 必然也坏）。
     *
     * <p>⚠ 键序：{@code e.fields} 若是新建的，{@code scope_in} 先落、{@code menu} 后落；
     * 若已存在则<b>两个键各自留在原位</b>（只换值）。
     *
     * @return 填充数（{@code filled}）。覆盖数 {@code overridden} <b>只在日志里</b>，
     *         所以 golden 把 {@code logs} 也当断言
     */
    public int fillFieldsFromPaths(List<ObjectNode> entities, List<JsonNode> docs) {
        Map<String, PathHit> best = new LinkedHashMap<>();
        Map<String, PathHit> joinIdx = new LinkedHashMap<>();
        Map<String, String> tops = new LinkedHashMap<>();
        Map<String, Map<String, List<String>>> endPaths = new LinkedHashMap<>();
        for (JsonNode item : docs) {
            String content = item != null && truthy(item.get("content")) ? jsStr(item.get("content")) : "";
            if (content.isEmpty()) {
                continue;
            }
            Matcher matcher = PATH_CELL.matcher(content);
            while (matcher.find()) {
                String cell = matcher.group(1);
                if (cell.length() > 120) {
                    continue;
                }
                List<String> segs = splitGtSegments(cell);
                if (segs.size() < 2) {
                    continue;
                }
                List<String> normSegs = new ArrayList<>();
                for (String segment : segs) {
                    normSegs.add(normalizeEntityName(segment));
                }
                String menu = String.join(">", segs);
                tops.put(normSegs.get(0), segs.get(0));
                for (int index = 1; index < segs.size(); index += 1) {
                    String cn = normSegs.get(index);
                    if (cn.isEmpty()) {
                        continue;
                    }
                    List<String> ancestors = new ArrayList<>(segs.subList(0, index));
                    PathHit prev = best.get(cn);
                    if (prev == null || ancestors.size() > prev.ancestors().size()) {
                        best.put(cn, new PathHit(ancestors, menu));
                    }
                    if (index == segs.size() - 1) {
                        endPaths.computeIfAbsent(cn, ignored -> new LinkedHashMap<>())
                                .put(menu, ancestors);
                    }
                }
                for (int j = 0; j < segs.size() - 1; j += 1) {
                    String jk = String.join("", normSegs.subList(j, normSegs.size()));
                    if (jk.isEmpty()) {
                        continue;
                    }
                    // j=0 是完整路径连写：实体名含末段，祖先链 = 去掉末段的全部段
                    List<String> jAnc = j == 0
                            ? new ArrayList<>(segs.subList(0, segs.size() - 1))
                            : new ArrayList<>(segs.subList(0, j));
                    PathHit jPrev = joinIdx.get(jk);
                    if (jPrev == null || jAnc.size() > jPrev.ancestors().size()) {
                        joinIdx.put(jk, new PathHit(jAnc, menu));
                    }
                }
                // 前缀形态：实体名 = 路径前 k 段连写，祖先链 = 其前 k-1 段
                for (int k = 2; k < segs.size(); k += 1) {
                    String pk = String.join("", normSegs.subList(0, k));
                    if (pk.isEmpty()) {
                        continue;
                    }
                    PathHit pPrev = joinIdx.get(pk);
                    List<String> pAnc = new ArrayList<>(segs.subList(0, k - 1));
                    if (pPrev == null || pAnc.size() > pPrev.ancestors().size()) {
                        joinIdx.put(pk, new PathHit(pAnc, String.join(">", segs.subList(0, k))));
                    }
                }
            }
        }
        if (best.isEmpty() && joinIdx.isEmpty()) {
            return 0;
        }
        // ROOT 实体名：顶级菜单段的 scope_in = [ROOT 名]。LLM 常不抽 ROOT（根由模板 starter graph
        // 提供）⇒ 回退路由注入的 rootTitle
        String rootName = null;
        for (ObjectNode entity : entities) {
            if (entity != null && "ROOT".equals(orEmpty(entity.get("type"))) && truthy(entity.get("name"))) {
                rootName = jsStr(entity.get("name"));
                break;
            }
        }
        if (rootName == null || rootName.isEmpty()) {
            rootName = rootTitle;
        }
        int filled = 0;
        for (ObjectNode entity : entities) {
            if (entity == null || !truthy(entity.get("name"))) {
                continue;
            }
            JsonNode existingFields = entity.get("fields");
            JsonNode existingScope = existingFields == null ? null : existingFields.get("scope_in");
            if (existingScope != null && existingScope.isArray() && existingScope.size() > 0) {
                continue;
            }
            String exact = normalizeEntityName(entity.get("name"));
            PathHit hit = best.get(exact);
            if (hit == null && tops.containsKey(exact) && rootName != null && !rootName.isEmpty()) {
                // 顶级菜单段：无祖先，scope_in 用 ROOT 功能名
                hit = new PathHit(List.of(rootName), jsStr(entity.get("name")));
            }
            if (hit == null) {
                // 后缀连写形式；实体名也可能带 '>' 原样抽出（LLM 照抄路径列），一并试连写形态
                PathHit joined = joinIdx.get(exact);
                if (joined == null) {
                    joined = joinIdx.get(exact.replace(">", ""));
                }
                if (joined != null) {
                    hit = joined;
                }
            }
            if (hit == null) {
                // 「父-尾段」形式：功能名称带上级前缀而路径列存尾段
                String rawName = jsStr(entity.get("name"));
                int dashIdx = rawName.lastIndexOf('-');
                if (dashIdx > 0) {
                    String tail = normalizeEntityName(rawName.substring(dashIdx + 1));
                    if (tail.length() >= 2 && best.get(tail) != null) {
                        hit = best.get(tail);
                    }
                }
            }
            if (hit == null) {
                continue;
            }
            ObjectNode fields = ensureFields(entity);
            setField(fields, "scope_in", firstN(hit.ancestors(), SCOPE_IN_LIMIT));
            setField(fields, "menu", TextNode.valueOf(hit.menu()));
            filled += 1;
        }
        // ── 源路径权威覆盖（仅修明确坏值）──
        int overridden = 0;
        for (ObjectNode entity : entities) {
            if (entity == null || !truthy(entity.get("name"))) {
                continue;
            }
            Map<String, List<String>> ep = endPaths.get(normalizeEntityName(entity.get("name")));
            if (ep == null) {
                continue;
            }
            List<String> authMenus = new ArrayList<>(ep.keySet());
            if (authMenus.size() != 1) {
                continue; // 同名末段多条路径（多处挂载）→ 无权威，不覆盖
            }
            String authMenu = authMenus.get(0);
            List<String> anc = ep.get(authMenu);
            ObjectNode fields = ensureFields(entity);
            JsonNode menuNode = fields.get("menu");
            String curMenu = menuNode != null && menuNode.isTextual()
                    ? JsonValues.jsTrim(menuNode.textValue())
                    : "";
            if (curMenu.isEmpty()) {
                setField(fields, "menu", TextNode.valueOf(authMenu)); // menu 缺失：只补 menu
                overridden += 1;
                continue;
            }
            boolean menuBad = curMenu.indexOf(REPLACEMENT_CHAR) >= 0
                    || (rootName != null && !rootName.isEmpty()
                        && !JsonValues.jsTrim(splitGt(curMenu).get(0)).equals(rootName));
            if (!menuBad) {
                continue; // menu 合法 → LLM 优先，不覆盖
            }
            setField(fields, "menu", TextNode.valueOf(authMenu));
            setField(fields, "scope_in", firstN(anc, SCOPE_IN_LIMIT));
            overridden += 1;
        }
        if (overridden > 0) {
            logger.debug("源路径权威覆盖：menu 与源数据对齐",
                    AppLog.fields().put("overridden", overridden).build());
        }
        if (filled > 0) {
            logger.debug("路径字段填充 scope_in/menu", AppLog.fields().put("filled", filled).build());
        }
        return filled;
    }

    /** {@code e.fields = e.fields || {}}——新建时追加在实体键序的<b>末尾</b>。 */
    private static ObjectNode ensureFields(ObjectNode entity) {
        JsonNode existing = entity.get("fields");
        if (truthy(existing) && JsonValues.isObject(existing)) {
            return (ObjectNode) existing;
        }
        ObjectNode fields = Json.obj();
        entity.set("fields", fields);
        return fields;
    }

    /** JS 的 {@code obj[k] = v}：已存在的键<b>留在原位</b>，只换值。 */
    private static void setField(ObjectNode fields, String key, JsonNode value) {
        fields.set(key, value);
    }

    private static ArrayNode firstN(List<String> items, int limit) {
        ArrayNode array = Json.arr();
        for (int index = 0; index < items.size() && index < limit; index += 1) {
            array.add(items.get(index));
        }
        return array;
    }

    /**
     * JS: {@code _dropFilenameEntities(entities, relations, docs)}——{@code /extract} 管线的 doc id
     * 是「文件名#chunkN」，提示词因此暴露文件名，LLM 常把文件名 / 知识库名抽成实体并挂上一大批
     * 子节点（<b>伪枢纽</b>，度数可达上百）。确定性修复：丢弃名字与文件名（归一化、去扩展名）
     * 相同或高度包含的实体及其全部关系；被释放的零关系子节点交由路径补边重新挂到真实父级。
     *
     * <p>⚠ 仅对 {@code …#chunkN} 形态的 doc id 生效（wiki 管线的文件路径 id 不受影响），
     * 且只认<b>第一个</b>匹配的 doc（{@code break}）——多文件合并抽取时以首文件名为准。
     *
     * <p>⚠ 包含判定加了长度比门槛（{@code n.length >= target.length * 0.6}），
     * 防止「手机银行」这类真实体被文件名「手机银行功能知识库-主库」吸收。
     *
     * @return {@code {entities, relations, dropped}} 三键，键序即契约
     */
    public ObjectNode dropFilenameEntities(List<ObjectNode> entities, List<ObjectNode> relations,
                                           List<JsonNode> docs) {
        String base = "";
        for (JsonNode item : docs == null ? List.<JsonNode>of() : docs) {
            JsonNode idNode = item == null || item.isNull() || item.isMissingNode() ? null : item.get("id");
            String id = truthy(idNode) ? jsStr(idNode) : "";
            if (!CHUNK_ID.matcher(id).find()) {
                continue;
            }
            base = FILE_EXT.matcher(id.substring(0, id.lastIndexOf('#'))).replaceAll("");
            break;
        }
        ObjectNode unchanged = filenameResult(entities, relations, 0);
        if (base.isEmpty()) {
            return unchanged;
        }
        String target = normalizeEntityName(base);
        if (target.isEmpty() || target.length() < 4) {
            return unchanged;
        }
        Set<String> droppedNames = new LinkedHashSet<>();
        List<ObjectNode> kept = new ArrayList<>();
        for (ObjectNode entity : entities) {
            String n = normalizeEntityName(entity.get("name"));
            if (n.isEmpty()) {
                kept.add(entity);
                continue;
            }
            boolean hit = n.equals(target)
                    || (n.length() >= target.length() * 0.6d
                        && (n.contains(target) || target.contains(n)));
            if (hit) {
                droppedNames.add(n);
            } else {
                kept.add(entity);
            }
        }
        if (droppedNames.isEmpty()) {
            return unchanged;
        }
        List<ObjectNode> rels = new ArrayList<>();
        for (ObjectNode relation : relations) {
            if (!droppedNames.contains(normalizeEntityName(relation.get("source")))
                    && !droppedNames.contains(normalizeEntityName(relation.get("target")))) {
                rels.add(relation);
            }
        }
        logger.debug("文件名实体守卫", AppLog.fields()
                .put("droppedEntities", entities.size() - kept.size())
                .put("droppedRelations", relations.size() - rels.size())
                .build());
        return filenameResult(kept, rels, entities.size() - kept.size());
    }

    private static ObjectNode filenameResult(List<ObjectNode> entities, List<ObjectNode> relations, int dropped) {
        ObjectNode result = Json.obj();
        result.set("entities", arrayOf(entities));
        result.set("relations", arrayOf(relations));
        result.put("dropped", dropped);
        return result;
    }

    // ══════════════════════════ 路径补边与跳级边去冗余 ══════════════════════════

    /**
     * JS: {@code _attachOrphansFromPaths(entities, relations, docs)}——守卫链跑完后仍可能有一批
     * <b>零关系实体</b>（典型来源是文件名守卫刚释放出来的子节点）。表格的「菜单路径」列是
     * 权威层级证据，据此把这些实体挂回树上；父段没有实体就<b>建 CATEGORY 占位</b>并沿路径继续向上挂。
     *
     * <p>四道门禁与三个要点：
     * <ul>
     *   <li><b>schema 门禁</b>：模板没声明 {@code has_child} 就整条跳过（产出模板外的边类型会被校验拦）；</li>
     *   <li><b>「在树上」= 有 {@code has_child} 入边</b>：只有 {@code related_to} 等横切边的节点
     *       <b>不算</b>在树上（树骨架会平铺到根），menu 路径在手仍按路径补挂；</li>
     *   <li><b>端点合法性</b>：补边跑在端点守卫<b>之后</b>，自身产出的边必须一次合法
     *       （父段实体可能被 LLM 标成 LEAF，{@code LEAF→LEAF} 的 {@code has_child} 会被拦）；</li>
     *   <li><b>顶级菜单段</b>（路径第一段）只作为父出现、不进 {@code parentCount}，零关系时挂到 ROOT；</li>
     *   <li>⚠ 遍历的是 {@code entities.slice()}（<b>副本</b>）——循环里会往 {@code entities} push 占位节点；</li>
     *   <li>⚠ {@code bestParent} 取计数最大的父，<b>并列时取 {@code Object.keys} 序的第一个</b>
     *       （判定是严格 {@code >}）⇒ 必须用 {@link #jsKeys} 而不是 {@code Map} 的自然遍历序；</li>
     *   <li>⚠ 向上续挂有 {@code guardLoop < 8} 的环守卫，且父段已有实体时<b>链就地闭合</b>。</li>
     * </ul>
     *
     * <p>⚠ 键序即契约：这里 push 的边是 {@code source,target,type,sourceDoc,confidence}，
     * 与 {@link #coerceRelation} 的 {@code source,type,target,…} <b>顺序不同</b>；
     * 占位实体是 {@code name,type,description,sourceDoc,confidence}（<b>无 {@code sourceChunk}</b>）。
     *
     * @return 传入的<b>同一个</b> {@code relations}（已就地 push），无路径证据时原样返回
     */
    public List<ObjectNode> attachOrphansFromPaths(List<ObjectNode> entities, List<ObjectNode> relations,
                                                   List<JsonNode> docs) {
        if (!truthy(relationTypes.get("has_child"))) {
            return relations;
        }
        Map<String, Map<String, Integer>> parentCount = new LinkedHashMap<>();
        Map<String, String> displayOf = new LinkedHashMap<>();
        Set<String> topSegs = new LinkedHashSet<>();
        for (JsonNode item : docs == null ? List.<JsonNode>of() : docs) {
            String content = item != null && truthy(item.get("content")) ? jsStr(item.get("content")) : "";
            if (content.isEmpty()) {
                continue;
            }
            Matcher matcher = PATH_CELL.matcher(content);
            while (matcher.find()) {
                String cell = matcher.group(1);
                if (cell.length() > 120) {
                    continue;
                }
                // ⚠ 这里是 split('>').map(trim)——**不做** filter(Boolean)，与其它三处不同
                List<String> segs = splitGtTrimmed(cell);
                String firstNorm = normalizeEntityName(segs.get(0));
                if (!firstNorm.isEmpty()) {
                    topSegs.add(firstNorm);
                }
                for (int index = 1; index < segs.size(); index += 1) {
                    String parent = segs.get(index - 1);
                    String child = segs.get(index);
                    if (parent.isEmpty() || child.isEmpty() || parent.equals(child)) {
                        continue;
                    }
                    String pn = normalizeEntityName(parent);
                    String cn = normalizeEntityName(child);
                    if (pn.isEmpty() || cn.isEmpty() || pn.equals(cn)) {
                        continue;
                    }
                    String seenParent = displayOf.get(pn);
                    if (seenParent == null || seenParent.isEmpty()) {
                        displayOf.put(pn, parent);
                    }
                    String seenChild = displayOf.get(cn);
                    if (seenChild == null || seenChild.isEmpty()) {
                        displayOf.put(cn, child);
                    }
                    parentCount.computeIfAbsent(cn, ignored -> new LinkedHashMap<>()).merge(pn, 1, Integer::sum);
                }
            }
        }
        if (parentCount.isEmpty()) {
            return relations;
        }
        Set<String> hasChildIn = new LinkedHashSet<>();
        Set<String> relKeys = new LinkedHashSet<>();
        for (ObjectNode relation : relations) {
            if ("has_child".equals(orEmpty(relation.get("type")))) {
                hasChildIn.add(jsStr(relation.get("target")));
            }
            relKeys.add(normalizeEntityName(relation.get("source")) + "|"
                    + normalizeEntityName(relation.get("target")) + "|" + jsStr(relation.get("type")));
        }
        Map<String, ObjectNode> byName = new LinkedHashMap<>();
        for (ObjectNode entity : entities) {
            String norm = normalizeEntityName(entity.get("name"));
            if (!norm.isEmpty()) {
                byName.putIfAbsent(norm, entity);
            }
        }
        JsonNode hasChildDef = relationTypes.get("has_child");
        JsonNode sourceTypes = hasChildDef.get("source_types");
        JsonNode targetTypes = hasChildDef.get("target_types");
        ObjectNode rootEntity = null;
        for (ObjectNode entity : entities) {
            if (entity != null && "ROOT".equals(orEmpty(entity.get("type"))) && truthy(entity.get("name"))) {
                rootEntity = entity;
                break;
            }
        }
        int attached = 0;
        int createdCount = 0;
        for (ObjectNode entity : new ArrayList<>(entities)) {
            if (hasChildIn.contains(jsStr(entity.get("name")))) {
                continue;
            }
            String exact = normalizeEntityName(entity.get("name"));
            String childNorm = null;
            if (!exact.isEmpty() && parentCount.containsKey(exact)) {
                childNorm = exact;
            } else {
                // 「上级-尾段」形式：功能名常带「上级-」前缀，而路径列存的是尾段
                String dashed = orEmpty(entity.get("name"));
                int dash = dashed.lastIndexOf('-');
                if (dash > 0) {
                    String tail = normalizeEntityName(jsStr(entity.get("name")).substring(dash + 1));
                    if (!tail.isEmpty() && tail.length() >= 2 && parentCount.containsKey(tail)) {
                        childNorm = tail;
                    }
                }
            }
            if (childNorm == null) {
                if (rootEntity != null && entity != rootEntity && !"ROOT".equals(orEmpty(entity.get("type")))
                        && !exact.isEmpty() && topSegs.contains(exact)
                        && allowHasChild(sourceTypes, targetTypes, rootEntity.get("type"), entity.get("type"))) {
                    String rootKey = normalizeEntityName(rootEntity.get("name")) + "|" + exact + "|has_child";
                    if (relKeys.add(rootKey)) {
                        relations.add(pathEdge(rootEntity.get("name"), jsStr(entity.get("name"))));
                        attached += 1;
                    }
                }
                continue;
            }
            String curNorm = childNorm;
            String curRaw = jsStr(entity.get("name"));
            int guardLoop = 0;
            while (guardLoop++ < ORPHAN_GUARD_LIMIT) {
                String parentNorm = bestParent(parentCount, curNorm);
                if (parentNorm == null || parentNorm.isEmpty() || parentNorm.equals(curNorm)) {
                    break;
                }
                ObjectNode srcEnt = byName.get(parentNorm);
                ObjectNode tgtEnt = byName.get(normalizeEntityName(curRaw));
                JsonNode stType = srcEnt != null ? srcEnt.get("type") : TextNode.valueOf("CATEGORY");
                JsonNode ttType = tgtEnt != null ? tgtEnt.get("type") : TextNode.valueOf("LEAF");
                if (!allowHasChild(sourceTypes, targetTypes, stType, ttType)) {
                    break;
                }
                if (relKeys.add(parentNorm + "|" + curNorm + "|has_child")) {
                    relations.add(pathEdge(TextNode.valueOf(displayName(displayOf, parentNorm)), curRaw));
                    attached += 1;
                }
                if (byName.containsKey(parentNorm)) {
                    break;
                }
                ObjectNode placeholder = pathParentEntity(displayName(displayOf, parentNorm));
                byName.put(parentNorm, placeholder);
                entities.add(placeholder);
                createdCount += 1;
                curNorm = parentNorm;
                curRaw = placeholder.get("name").textValue();
            }
        }
        if (attached > 0 || createdCount > 0) {
            logger.debug("路径补边", AppLog.fields()
                    .put("attached", attached).put("createdParents", createdCount).build());
        }
        return relations;
    }

    /** {@code bestParent(norm)}：计数最大的父段；并列时取 {@code Object.keys} 序的<b>第一个</b>。 */
    private static String bestParent(Map<String, Map<String, Integer>> parentCount, String norm) {
        Map<String, Integer> candidates = parentCount.get(norm);
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        String best = null;
        int bestCount = -1;
        for (String parent : jsKeys(candidates)) {
            int count = candidates.getOrDefault(parent, 0);
            if (count > bestCount) {
                bestCount = count;
                best = parent;
            }
        }
        return best;
    }

    /**
     * {@code allowHasChild(st, tt)}——{@code has_child} 的端点类型检查。
     *
     * <p>⚠ Node 写的是 {@code !hcDef.source_types || !hcDef.source_types.length}：
     * {@code source_types} 不是数组时 {@code .length} 是 {@code undefined} ⇒ 同样走「放行」支路。
     * Java 的 {@link #jsLength} 对非字符串 / 非数组返回 NaN，而 {@code NaN == 0} 为假 ⇒
     * 必须写成 {@code !(length > 0)} 才能把 NaN 归到「放行」那一侧。
     */
    private static boolean allowHasChild(JsonNode sourceTypes, JsonNode targetTypes,
                                         JsonNode sourceType, JsonNode targetType) {
        if (!truthy(sourceTypes) || !(jsLength(sourceTypes) > 0d)
                || !truthy(targetTypes) || !(jsLength(targetTypes) > 0d)) {
            return true;
        }
        return jsContains(sourceTypes, sourceType) && jsContains(targetTypes, targetType);
    }

    /** {@code displayOf[norm] || norm}：占位实体 / 补边端点用首见显示名，没有就退回归一名。 */
    private static String displayName(Map<String, String> displayOf, String norm) {
        String display = displayOf.get(norm);
        return display == null || display.isEmpty() ? norm : display;
    }

    /** 路径补边产出的 {@code has_child}：键序 {@code source,target,type,sourceDoc,confidence}。 */
    private static ObjectNode pathEdge(JsonNode source, String target) {
        ObjectNode relation = Json.obj();
        if (source != null && !source.isMissingNode()) {
            relation.set("source", source);
        }
        relation.put("target", target);
        relation.put("type", "has_child");
        relation.put("sourceDoc", "path-derived");
        Json.putNumber(relation, "confidence", 0.95);
        return relation;
    }

    /** 路径父级占位实体：键序 {@code name,type,description,sourceDoc,confidence}（<b>无 sourceChunk</b>）。 */
    private static ObjectNode pathParentEntity(String name) {
        ObjectNode entity = Json.obj();
        entity.put("name", name);
        entity.put("type", "CATEGORY");
        entity.put("description", "由「菜单路径」列推导的上级节点");
        entity.put("sourceDoc", "path-derived");
        Json.putNumber(entity, "confidence", 0.95);
        return entity;
    }

    /** {@code edits} 的一项：把第 {@code index} 条关系的 {@code source} 改写成 {@code source}。 */
    private record EdgeEdit(int index, String source) { }

    /**
     * JS: {@code _dropRedundantAncestorEdges(entities, relations)}——LLM 常给同一个子节点同时挂
     * 「祖父边」和「父边」（跳级），或多块抽取各出一条同父重复边。{@code fields.menu} 是权威路径证据，
     * 据此把入边收敛到<b>唯一正确父级</b>。四条规则按序判定，命中即 {@code return}：
     * <ol>
     *   <li><b>规则 0</b>（无路径证据）：target 既无 menu 也不是顶级段，{@code has_child} 入边
     *       <b>全部</b>来自 ROOT 且该 target 还有其它类型的边维持连接 ⇒ 撤掉这些 ROOT 边
     *       （清空壳顶级分支）。多父并存（无证据判定谁对）与仅剩 ROOT 边的真孤儿<b>都不动</b>；</li>
     *   <li><b>规则 1</b>（target 是顶级段）：唯一父级是 ROOT——已有 ROOT 边则只留第一条，
     *       没有则<b>改写</b>首条入边的 {@code source} 指向 ROOT、其余丢弃；</li>
     *   <li><b>规则 2</b>（menu 倒数第二段 = 路径声明的父级）：同规则 1 的形状，只保留该父级的边。
     *       父级实体缺失时做<b>唯一前缀模糊匹配</b>（LLM 常给路径段起短名，如「首页」→
     *       「首页（总览和列表页）」），恰好命中 1 个才用；</li>
     *   <li><b>规则 3</b>（正确父级实体不存在）：按「祖先深度」去冗余，只留最深的一条 + 同深去重，
     *       非祖先（深度 -1，横向多父合法）不动。</li>
     * </ol>
     *
     * <p>⚠ {@code topSegs} 的门禁与 {@link #promoteTopLevelDomains} 同源：路径<b>首段必须是根名</b>
     * （{@code rootTitle} 或某个 ROOT 实体），否则幻觉路径「账户服务&gt;银行卡&gt;余额」会把
     * 「银行卡」误判成顶级段而被规则 1 误挂 ROOT；含 U+FFFD 的乱码段同样不具备证据资格。
     *
     * <p>⚠ 两处遍历序是契约：{@code topSegs} 建表遍历 {@code Object.keys(menuOf)}、
     * 主循环遍历 {@code Object.keys(inEdges)}、模糊匹配遍历 {@code Object.keys(nodeByName)}
     * ⇒ 一律走 {@link #jsKeys}（JS 的数组索引键会<b>数值升序前置</b>）。
     *
     * @return 有改动时是<b>过滤后的新列表</b>，无改动时返回传入的同一个列表；
     *         入边改写（{@code edits}）是<b>就地改 {@code source} 的值</b>，键位不动
     */
    public List<ObjectNode> dropRedundantAncestorEdges(List<ObjectNode> entities, List<ObjectNode> relations) {
        Map<String, List<String>> menus = new LinkedHashMap<>();
        for (ObjectNode entity : entities) {
            if (entity == null || !truthy(entity.get("name"))) {
                continue;
            }
            String menu = menuOf(entity);
            if (menu != null) {
                menus.put(jsStr(entity.get("name")), splitGtSegments(menu));
            }
        }
        Set<String> rootNames = new LinkedHashSet<>();
        if (rootTitle != null) {
            rootNames.add(rootTitle);
        }
        for (ObjectNode entity : entities) {
            if (entity != null && truthy(entity.get("name")) && "ROOT".equals(orEmpty(entity.get("type")))) {
                rootNames.add(jsStr(entity.get("name")));
            }
        }
        Set<String> topSegs = new LinkedHashSet<>();
        for (String name : jsKeys(menus)) {
            List<String> menu = menus.get(name);
            if (menu.size() >= 2 && rootNames.contains(menu.get(0))
                    && menu.get(1).indexOf(REPLACEMENT_CHAR) < 0) {
                topSegs.add(menu.get(1));
            }
        }
        Map<String, ObjectNode> nodeByName = new LinkedHashMap<>();
        for (ObjectNode entity : entities) {
            if (entity != null && truthy(entity.get("name"))) {
                nodeByName.putIfAbsent(jsStr(entity.get("name")), entity);
            }
        }
        Map<String, List<Integer>> inEdges = new LinkedHashMap<>();
        for (int index = 0; index < relations.size(); index += 1) {
            ObjectNode relation = relations.get(index);
            if (!"has_child".equals(orEmpty(relation.get("type"))) || !truthy(relation.get("target"))) {
                continue;
            }
            inEdges.computeIfAbsent(jsStr(relation.get("target")), ignored -> new ArrayList<>()).add(index);
        }
        Set<Integer> dropIdx = new LinkedHashSet<>();
        List<EdgeEdit> edits = new ArrayList<>();
        for (String target : jsKeys(inEdges)) {
            List<Integer> idxs = inEdges.get(target);
            List<String> tMenu = menus.get(target);
            if (tMenu == null || tMenu.size() < 2) {
                if (tMenu == null && !topSegs.contains(target)) {
                    List<Integer> rootIn = new ArrayList<>();
                    for (Integer index : idxs) {
                        if (rootNames.contains(jsStr(relations.get(index).get("source")))) {
                            rootIn.add(index);
                        }
                    }
                    if (!rootIn.isEmpty() && rootIn.size() == idxs.size()) {
                        Set<Integer> rootInSet = new LinkedHashSet<>(rootIn);
                        boolean hasOther = false;
                        for (int index = 0; index < relations.size(); index += 1) {
                            ObjectNode relation = relations.get(index);
                            if (!rootInSet.contains(index)
                                    && (jsStr(relation.get("source")).equals(target)
                                        || jsStr(relation.get("target")).equals(target))) {
                                hasOther = true;
                                break;
                            }
                        }
                        if (hasOther) {
                            dropIdx.addAll(rootIn);
                        }
                    }
                }
                continue;
            }
            String rootName = tMenu.get(0);
            if (topSegs.contains(target) && !rootName.equals(target)) {
                List<Integer> rootEdges = edgesFromSource(relations, idxs, rootName);
                if (rootEdges.isEmpty()) {
                    edits.add(new EdgeEdit(idxs.get(0), rootName));
                    dropIdx.addAll(idxs.subList(1, idxs.size()));
                } else {
                    Integer first = rootEdges.get(0);
                    for (Integer index : idxs) {
                        if (!rootEdges.contains(index) || !index.equals(first)) {
                            dropIdx.add(index);
                        }
                    }
                }
                continue;
            }
            String parentName = tMenu.get(tMenu.size() - 2);
            ObjectNode parentNode = nodeByName.get(parentName);
            if (parentNode == null && parentName.length() >= 2) {
                List<String> fuzzy = new ArrayList<>();
                for (String name : jsKeys(nodeByName)) {
                    if (name.length() >= 2 && parentName.startsWith(name)) {
                        fuzzy.add(name);
                    }
                }
                if (fuzzy.size() == 1) {
                    parentNode = nodeByName.get(fuzzy.get(0));
                }
            }
            if (parentNode != null && !jsStr(parentNode.get("name")).equals(target)) {
                String parentNameStr = jsStr(parentNode.get("name"));
                List<Integer> keep = edgesFromSource(relations, idxs, parentNameStr);
                if (keep.isEmpty()) {
                    edits.add(new EdgeEdit(idxs.get(0), parentNameStr));
                    dropIdx.addAll(idxs.subList(1, idxs.size()));
                } else {
                    Integer first = keep.get(0);
                    for (Integer index : idxs) {
                        if (!keep.contains(index) || !index.equals(first)) {
                            dropIdx.add(index);
                        }
                    }
                }
                continue;
            }
            if (idxs.size() < 2) {
                continue;
            }
            List<Integer> depths = new ArrayList<>();
            for (Integer index : idxs) {
                depths.add(ancestorDepth(relations, menus, index, tMenu));
            }
            int maxDepth = depths.get(0);
            for (Integer depth : depths) {
                maxDepth = Math.max(maxDepth, depth);
            }
            if (maxDepth < 1) {
                continue;
            }
            Integer firstMax = null;
            for (int j = 0; j < depths.size(); j += 1) {
                if (depths.get(j) == maxDepth) {
                    firstMax = idxs.get(j);
                    break;
                }
            }
            for (int j = 0; j < idxs.size(); j += 1) {
                int depth = depths.get(j);
                Integer index = idxs.get(j);
                if (depth >= 1 && depth < maxDepth) {
                    dropIdx.add(index);
                }
                if (depth == maxDepth && !index.equals(firstMax)) {
                    dropIdx.add(index);
                }
            }
        }
        for (EdgeEdit edit : edits) {
            relations.get(edit.index()).put("source", edit.source());
        }
        int dropped = dropIdx.size();
        if (dropped == 0 && edits.isEmpty()) {
            return relations;
        }
        logger.debug("跳级边去冗余", AppLog.fields()
                .put("dropped", dropped).put("redirected", edits.size()).build());
        List<ObjectNode> kept = new ArrayList<>();
        for (int index = 0; index < relations.size(); index += 1) {
            if (!dropIdx.contains(index)) {
                kept.add(relations.get(index));
            }
        }
        return kept;
    }

    /** {@code idxs.filter(i => String(relations[i].source) === source)}。 */
    private static List<Integer> edgesFromSource(List<ObjectNode> relations, List<Integer> idxs, String source) {
        List<Integer> hits = new ArrayList<>();
        for (Integer index : idxs) {
            if (jsStr(relations.get(index).get("source")).equals(source)) {
                hits.add(index);
            }
        }
        return hits;
    }

    /**
     * 规则 3 的「祖先深度」：①source 名 == target menu 倒数第二段 ⇒ {@code len-1}（同名实体多 Sheet
     * 挂载时父级自身 menu 可能与 target 路径分叉，<b>名字匹配优先</b>）；②source 的 menu 是 target
     * menu 的<b>真前缀</b> ⇒ 前缀段数；③source 无 menu 但名字 == target menu 首段（ROOT 跳级）⇒ 1；
     * 否则 -1（非祖先，横向多父合法不动）。
     */
    private static int ancestorDepth(List<ObjectNode> relations, Map<String, List<String>> menus,
                                     int index, List<String> tMenu) {
        String src = jsStr(relations.get(index).get("source"));
        if (src.equals(tMenu.get(tMenu.size() - 2))) {
            return tMenu.size() - 1;
        }
        List<String> sm = menus.get(src);
        if (sm != null && !sm.isEmpty() && sm.size() < tMenu.size()
                && String.join(">", tMenu.subList(0, sm.size())).equals(String.join(">", sm))) {
            return sm.size();
        }
        if (sm == null && src.equals(tMenu.get(0))) {
            return 1;
        }
        return -1;
    }
    // ══════════════════════════ 3D-2b：7 个出网方法 ══════════════════════════

    /** {@code await new Promise(r => setTimeout(r, 2000))}：首抽失败的重试退避。 */
    static final long RETRY_BACKOFF_MILLIS = 2000L;
    /** {@code count < 3}：一块抽到的实体少于 3 个就再扫一遍（gleaning）。 */
    static final int GLEAN_ENTITY_THRESHOLD = 3;
    /** {@code byDoc[did].slice(0, 30)}：跨块发现时每块的实体行数上限。 */
    static final int CROSS_CHUNK_ENTITY_CAP = 30;
    /** {@code existingRelations.slice(0, 40)}：跨块发现时已有关系的摘要行数上限。 */
    static final int CROSS_CHUNK_RELATION_CAP = 40;
    /** {@code var BATCH = 30}：孤儿修复的 A+B 混合批大小（防 prompt 过长）。 */
    static final int REPAIR_BATCH = 30;
    /** {@code remaining.length <= 10}：超过就认定 LLM 批次异常，保守不挂（避免大规模误挂污染图）。 */
    static final int ROOT_FALLBACK_LIMIT = 10;
    /** {@code rp.scope_in.map(…).filter(Boolean).slice(0, 8)}。 */
    static final int SCOPE_TAG_LIMIT = 8;
    /** {@code String(e.description || '').slice(0, 80)}。 */
    static final int REPAIR_DESC_LIMIT = 80;
    /** LLM 孤儿修复产出的边的 {@code sourceDoc} 标记。 */
    static final String ORPHAN_REPAIR_DOC = "llm-orphan-repair";

    /**
     * JS: {@code _callLLM(prompt, systemPrompt)}——委托给注入的 {@link LlmCall}。
     *
     * <p>生产实现是 {@link RoutedExtractorLlm}（{@code _callLLM} 的逐字移植）。本类<b>不</b>内联
     * HTTP 逻辑：{@code core} 模块要保持零出站依赖，而四个调用点
     * （{@code _extractBatch} / {@code extractFromDocsResumable} 的首抽与 gleaning /
     * {@code _discoverCrossChunkRelations} / {@code _repairOrphansAndGaps}）的 catch 都要读
     * {@code e.message}，收在一个接缝上才能保证四处的失败文案同源。
     *
     * @return 模型正文；{@code null} 表示 JS 的 {@code undefined}（{@code content} 字段缺失）
     */
    public String callLlm(String prompt, String systemPrompt) {
        if (llm == null) {
            throw new IllegalStateException("GraphExtractor 未装配 LlmCall：出网方法需要它"
                    + "（生产用 RoutedExtractorLlm，对拍用脚本化 fake）");
        }
        return llm.call(prompt, systemPrompt);
    }

    /**
     * {@code _parseExtractionResult(llmOut, batch)} 前面那步 {@code llmOutput.match(/```…```/)}：
     * {@code llmOut} 为 {@code undefined} 时抛 TypeError，<b>不是</b> {@code parseError}。
     *
     * <p>这条区别在可续跑通道上是有后果的：TypeError 走 {@code catch (e)} 分支
     * （{@code failedDocs[].error} 是 {@code String(e2.message)} 原文），
     * {@code parseError} 走前一个分支（{@code error} 带「解析失败(已重试): 」前缀）。
     * 把 {@code null} 折成空串会让两条支路合流、文案分叉。
     */
    private ObjectNode parseLlmOutput(String llmOutput, List<JsonNode> batch) {
        if (llmOutput == null) {
            throw new LlmCallException("TypeError",
                    "Cannot read properties of undefined (reading 'match')");
        }
        return parseExtractionResult(llmOutput, batch);
    }

    /**
     * JS: {@code _extractBatch(docs, passType)}——按 {@code batchSize} 切片逐批抽取。
     *
     * <p>⚠ 单批失败<b>静默吞掉</b>（只 {@code console.error}），已抽到的批次照旧返回：
     * 这是「22 块里坏 1 块不至于整篇失败」的取舍，也是可续跑通道存在的原因
     * （{@code extractFromDocsResumable} 把同一件事改成记 {@code failedDocs}）。
     *
     * <p>⚠ 日志里的 {@code i} 是切片的<b>起始下标</b>而不是批号（{@code batchSize = 2} 时是 0 / 2 / 4）。
     *
     * <p>⚠ 上下文实体清单传的是<b>到目前为止</b>累积的 {@code allEntities}：批与批之间是串行的，
     * 后一批能看到前一批的产物，这是跨块去重的第一道（弱）防线。
     *
     * @return {@code {entities, relations, discardedTypeItems}}（键序即契约）
     */
    public ObjectNode extractBatch(List<JsonNode> docs, String passType) {
        List<JsonNode> items = docs == null ? List.of() : docs;
        List<ObjectNode> allEntities = new ArrayList<>();
        List<ObjectNode> allRelations = new ArrayList<>();
        int discardedTypeItems = 0;
        boolean isGlean = "glean".equals(passType);
        for (int i = 0; i < items.size(); i += batchSize) {
            List<JsonNode> batch = new ArrayList<>(items.subList(i, Math.min(i + batchSize, items.size())));
            String prompt = buildExtractionPrompt(batch, isGlean, arrayOf(allEntities));
            try {
                ObjectNode parsed = parseLlmOutput(callLlm(prompt, extractionSystemPrompt()), batch);
                allEntities.addAll(objectList(parsed.get("entities")));
                allRelations.addAll(objectList(parsed.get("relations")));
                discardedTypeItems += parsed.path("discardedTypeItems").asInt(0);
            } catch (RuntimeException error) {
                List<String> docIds = new ArrayList<>();
                for (JsonNode item : batch) {
                    if (item != null && truthy(item.get("id"))) {
                        docIds.add(jsStr(item.get("id")));
                    }
                }
                logger.warn("分块抽取批次失败（该批结果丢弃）", AppLog.fields()
                        .put("batch", Math.floorDiv(i, batchSize) + 1)
                        .list("docs", docIds)
                        .error("error", error)
                        .build());
            }
        }
        ObjectNode result = Json.obj();
        result.set("entities", arrayOf(allEntities));
        result.set("relations", arrayOf(allRelations));
        result.put("discardedTypeItems", discardedTypeItems);
        return result;
    }

    /**
     * JS: {@code _runExtraction(docs, options)}——公共抽取管线，<b>18 步</b>。
     *
     * <p>顺序本身就是契约，几处容易被「顺手整理」掉的理由：
     * <ol>
     *   <li>乱码恢复与合并名归一都跑在<b>消解之前</b>：让同名实体自然合并；</li>
     *   <li>文件名实体守卫跑在<b>跨块发现之前</b>：不让伪枢纽参与补抽，
     *       它释放出来的子节点交由后面的路径补边挂回真实父级；</li>
     *   <li>路径字段填充 / 路径父级升级 / 顶级段提升都跑在<b>端点守卫之前</b>：
     *       类型摇摆会让 {@code has_child} 端点非法被守卫改型成 {@code related_to}，层级语义尽失；</li>
     *   <li>{@code _enforceRelationEndpoints} 跑<b>两次</b>（对齐前后各一次）：
     *       对齐会把端点重写成不同 type 的实体，组合可能重新变非法；</li>
     *   <li>路径补边与跳级边去冗余跑在<b>守卫链末端</b>：被丢弃关系释放的孤儿在此确定性救回；</li>
     *   <li>LLM 孤儿修复跑在<b>最后</b>：质检前置，源数据菜单路径为空的行确定性无解。</li>
     * </ol>
     *
     * @return {@code {rawEntities, entities, relations, discardedTypeItems}}；
     *         {@code rawEntities} 是<b>消解前</b>的全量（{@code stats.entitiesExtracted} 用它）
     */
    public ObjectNode runExtraction(List<JsonNode> docs, JsonNode options) {
        List<JsonNode> items = docs == null ? List.of() : docs;
        JsonNode opts = JsonValues.orObject(options);
        ObjectNode pass1 = extractBatch(items, "first");
        List<ObjectNode> allEntities = objectList(pass1.get("entities"));
        List<ObjectNode> allRelations = objectList(pass1.get("relations"));
        int discardedTypeItems = pass1.path("discardedTypeItems").asInt(0);

        if (gleaningEnabled(opts.get("gleaning"))) {
            List<JsonNode> gleanDocs = new ArrayList<>();
            for (JsonNode doc : items) {
                JsonNode id = doc == null ? null : doc.get("id");
                int count = 0;
                for (ObjectNode entity : allEntities) {
                    if (jsStrictEquals(entity.get("sourceDoc"), id)) {
                        count += 1;
                    }
                }
                if (count < GLEAN_ENTITY_THRESHOLD) {
                    gleanDocs.add(doc);
                }
            }
            if (!gleanDocs.isEmpty()) {
                ObjectNode pass2 = extractBatch(gleanDocs, "glean");
                discardedTypeItems += pass2.path("discardedTypeItems").asInt(0);
                // 合并去重：实体按 name::type，关系按 source::type::target
                Set<String> existingKeys = new LinkedHashSet<>();
                for (ObjectNode entity : allEntities) {
                    existingKeys.add(entityKey(entity));
                }
                for (ObjectNode entity : objectList(pass2.get("entities"))) {
                    if (existingKeys.add(entityKey(entity))) {
                        allEntities.add(entity);
                    }
                }
                for (ObjectNode relation : objectList(pass2.get("relations"))) {
                    String key = orEmpty(relation.get("source")) + "::" + orEmpty(relation.get("type"))
                            + "::" + orEmpty(relation.get("target"));
                    boolean duplicated = false;
                    for (ObjectNode existing : allRelations) {
                        // ⚠ 已有边那侧是 `x.source + '::' + …`（String 强制），新边那侧是 `(r.source || '')`
                        if ((jsStr(existing.get("source")) + "::" + jsStr(existing.get("type"))
                                + "::" + jsStr(existing.get("target"))).equals(key)) {
                            duplicated = true;
                            break;
                        }
                    }
                    if (!duplicated) {
                        allRelations.add(relation);
                    }
                }
            }
        }

        Guarded guarded = runGuardChain(allEntities, allRelations, items);
        ObjectNode result = Json.obj();
        result.set("rawEntities", arrayOf(allEntities));
        result.set("entities", arrayOf(guarded.entities));
        result.set("relations", arrayOf(guarded.relations));
        result.put("discardedTypeItems", discardedTypeItems);
        return result;
    }

    /**
     * {@code _runExtraction} 与 {@code extractFromDocsResumable} <b>共用</b>的守卫链（14 步）。
     *
     * <p>两侧的调用序列在 Node 源码里逐字相同（只有变量名 {@code allRelations} / {@code rawRelations}
     * 与 {@code resolvedEntities} / {@code resolved} 不同），所以这里收成一个方法——
     * 拆成两份的话，任何一次「只改一边」都会让两条抽取通道的产物分叉，而这种分叉
     * 在 golden 上只体现为某一段红，很难归因。
     */
    private Guarded runGuardChain(List<ObjectNode> rawEntities, List<ObjectNode> rawRelations,
                                  List<JsonNode> docs) {
        List<ObjectNode> relations = repairMojibakeNames(rawEntities, rawRelations, docs);
        relations = normalizeMergedNames(rawEntities, relations);
        List<ObjectNode> resolved = resolveEntities(rawEntities);
        ObjectNode conflicts = detectAndResolveConflicts(resolved, relations);
        resolved = objectList(conflicts.get("entities"));
        relations = objectList(conflicts.get("relations"));
        ObjectNode dropped = dropFilenameEntities(resolved, relations, docs);
        resolved = objectList(dropped.get("entities"));
        relations = objectList(dropped.get("relations"));
        fillFieldsFromPaths(resolved, docs);
        promotePathParents(resolved);
        promoteTopLevelDomains(resolved);
        List<ObjectNode> crossChunk = discoverCrossChunkRelations(resolved, relations, docs);
        if (!crossChunk.isEmpty()) {
            List<ObjectNode> joined = new ArrayList<>(relations);
            joined.addAll(crossChunk);
            relations = joined;
        }
        resolved = enforceRootUniqueness(resolved, relations);
        relations = enforceRelationEndpoints(resolved, relations);
        relations = alignRelationEndpoints(resolved, relations);
        relations = enforceRelationEndpoints(resolved, relations);
        relations = attachOrphansFromPaths(resolved, relations, docs);
        relations = dropRedundantAncestorEdges(resolved, relations);
        relations = repairOrphansAndGaps(resolved, relations);
        return new Guarded(resolved, relations, crossChunk.size());
    }

    /** 守卫链的三个产物：消解后的实体、最终关系、跨块补抽到的关系条数（只进 resumable 的 stats）。 */
    private record Guarded(List<ObjectNode> entities, List<ObjectNode> relations, int crossChunkRelations) { }

    /**
     * JS: {@code extractFromContent(docs, options)}——上传内容直抽（不落盘、不建缓存）。
     *
     * <p>{@code stats} 的键序是契约（{@code documentsScanned, entitiesExtracted, entitiesResolved,
     * relationsExtracted, discardedTypeItems, gleaningPass, timeMs, builtAt}）：
     * 比 {@code extractFromDocsResumable} 的少 {@code crossChunkRelations} 与 {@code gleanFailed}
     * 两键——两个 stats 形状<b>不同</b>，不要互相「补齐」。
     *
     * @throws LlmCallException jsName {@code Error}，文案 {@code No documents provided}
     */
    public ObjectNode extractFromContent(List<JsonNode> docs, JsonNode options) {
        long startTime = clock.nowMillis();
        if (docs == null || docs.isEmpty()) {
            throw new LlmCallException("Error", "No documents provided");
        }
        JsonNode opts = JsonValues.orObject(options);
        ObjectNode extraction = runExtraction(docs, opts);
        ObjectNode result = Json.obj();
        result.set("entities", extraction.get("entities"));
        result.set("relations", extraction.get("relations"));
        result.set("stats", stats(docs.size(), size(extraction.get("rawEntities")),
                size(extraction.get("entities")), size(extraction.get("relations")), 0,
                extraction.path("discardedTypeItems").asInt(0),
                gleaningEnabled(opts.get("gleaning")), 0, false, startTime));
        return result;
    }

    /**
     * {@code stats} 的两种形状共用一个构造器；{@code resumable} 为假时<b>不写</b>
     * {@code crossChunkRelations} 与 {@code gleanFailed} 两键（Node 的两个对象字面量本就不同）。
     */
    private ObjectNode stats(int documentsScanned, int entitiesExtracted, int entitiesResolved,
                             int relationsExtracted, int crossChunkRelations, int discardedTypeItems,
                             boolean gleaningPass, int gleanFailed, boolean resumable, long startTime) {
        ObjectNode stats = Json.obj();
        stats.put("documentsScanned", documentsScanned);
        stats.put("entitiesExtracted", entitiesExtracted);
        stats.put("entitiesResolved", entitiesResolved);
        stats.put("relationsExtracted", relationsExtracted);
        if (resumable) {
            stats.put("crossChunkRelations", crossChunkRelations);
        }
        stats.put("discardedTypeItems", discardedTypeItems);
        stats.put("gleaningPass", gleaningPass);
        if (resumable) {
            stats.put("gleanFailed", gleanFailed);
        }
        stats.put("timeMs", clock.nowMillis() - startTime);
        stats.put("builtAt", clock.isoTimestamp());
        return stats;
    }

    /**
     * JS: {@code extractFromDocsResumable(docs, options)}——可断点续跑的逐块抽取。
     *
     * <p>与 {@link #extractBatch} 的<b>关键差异</b>：单块失败不再静默吞掉，而是记进
     * {@code failedDocs} 交由调用方明示与续跑。两条失败支路的文案不同，别合流：
     * <ul>
     *   <li><b>{@code parseError}</b>（回包能拿到但解析不出实体 JSON）⇒ 歇 2s 重试一次，
     *       仍失败记 {@code "解析失败(已重试): " + parseError}；</li>
     *   <li><b>抛异常</b>（路由没配 / 超时 / 传输错误 / {@code content} 缺失的 TypeError /
     *       甚至 {@code onDocDone} 回调自己抛）⇒ 歇 2s 重试一次，仍失败记
     *       {@code String((e2 && e2.message) || e2).slice(0, 200)}。</li>
     * </ul>
     * 两种情况都<b>不落 checkpoint</b>（下次续跑重试本块）。
     *
     * <p>gleaning 规则与 {@link #runExtraction} 一致（首抽实体 &lt; 3 的块再扫一遍），但走受限并发
     * 且逐块回调 {@code onGleanDone}；<b>单块 gleaning 失败只计 {@code stats.gleanFailed}</b>，
     * 不进 {@code failedDocs}、不重试（首抽已成功，gleaning 是增益扫描）。
     * {@code completed} 命中的块直接 concat 且<b>不触发 {@code onDocDone}</b>；
     * {@code gleaned} 命中的块<b>先 merge 再触发 {@code onGleanDone}</b>。
     *
     * @return {@code {entities, relations, resumed, failedDocs, stats}}（键序即契约）
     * @throws LlmCallException jsName {@code Error}，文案 {@code No documents provided}
     */
    public ObjectNode extractFromDocsResumable(List<JsonNode> docs, ResumableOptions options) {
        ResumableOptions opts = options == null ? new ResumableOptions() : options;
        long startTime = clock.nowMillis();
        if (docs == null || docs.isEmpty()) {
            throw new LlmCallException("Error", "No documents provided");
        }
        List<JsonNode> items = docs;
        JsonNode completed = opts.completed();
        ResumableState state = new ResumableState();
        int concurrency = clampConcurrency(opts.concurrency());

        // 受限并发抽取：qwen-plus 实测 ~128s/块，全串行长文档过慢（22 块 ≈ 47 分钟），
        // 3 并发 ≈ 16 分钟。失败隔离与逐块 checkpoint 落盘语义不变；
        // Node 靠 JS 单线程免锁，Java 侧对 state 的所有读写都上同一把锁。
        AtomicInteger nextIndex = new AtomicInteger(0);
        Runnable worker = () -> {
            int index;
            while ((index = nextIndex.getAndIncrement()) < items.size()) {
                JsonNode doc = items.get(index);
                JsonNode idNode = doc == null ? null : doc.get("id");
                String docId = jsStr(idNode);
                JsonNode hit = completed == null ? null : completed.get(docId);
                if (truthy(hit)) {
                    synchronized (state) {
                        state.rawEntities.addAll(objectList(hit.get("entities")));
                        state.rawRelations.addAll(objectList(hit.get("relations")));
                        state.resumed += 1;
                    }
                    continue;
                }
                try {
                    ObjectNode parsed = firstPass(doc, state);
                    if (truthy(parsed.get("parseError"))) {
                        // 空输出 / 截断多为网关瞬时抖动：歇 2s 重试一次，仍失败才记失败块
                        sleeper.sleep(RETRY_BACKOFF_MILLIS);
                        parsed = firstPass(doc, state);
                        if (truthy(parsed.get("parseError"))) {
                            addFailedDoc(state, idNode,
                                    "解析失败(已重试): " + jsStr(parsed.get("parseError")));
                            continue;
                        }
                    }
                    commit(state, parsed, docId, opts.docDone());
                } catch (RuntimeException error) {
                    sleeper.sleep(RETRY_BACKOFF_MILLIS);
                    try {
                        ObjectNode parsed = firstPass(doc, state);
                        if (truthy(parsed.get("parseError"))) {
                            throw new LlmCallException("Error",
                                    "解析失败(已重试): " + jsStr(parsed.get("parseError")));
                        }
                        commit(state, parsed, docId, opts.docDone());
                    } catch (RuntimeException retryError) {
                        addFailedDoc(state, idNode, slice(jsErrorMessageOf(retryError), 200));
                    }
                }
            }
        };
        runWorkers(items.size(), concurrency, worker);

        if (opts.gleaningEnabled()) {
            glean(items, opts, state, concurrency);
        }

        Guarded guarded = runGuardChain(state.rawEntities, state.rawRelations, items);
        ObjectNode result = Json.obj();
        result.set("entities", arrayOf(guarded.entities()));
        result.set("relations", arrayOf(guarded.relations()));
        result.put("resumed", state.resumed);
        result.set("failedDocs", arrayOf(state.failedDocs));
        result.set("stats", stats(items.size(), state.rawEntities.size(), guarded.entities().size(),
                guarded.relations().size(), guarded.crossChunkRelations(), state.discardedTypeItems,
                opts.gleaningEnabled(), state.gleanFailed, true, startTime));
        return result;
    }

    /** 首抽的一次尝试：prompt 里带上<b>到目前为止</b>已累积的实体（并发下这段上下文不是契约）。 */
    private ObjectNode firstPass(JsonNode doc, ResumableState state) {
        List<JsonNode> batch = Collections.singletonList(doc);
        List<ObjectNode> context;
        synchronized (state) {
            context = new ArrayList<>(state.rawEntities);
        }
        String prompt = buildExtractionPrompt(batch, false, arrayOf(context));
        return parseLlmOutput(callLlm(prompt, extractionSystemPrompt()), batch);
    }

    private void commit(ResumableState state, ObjectNode parsed, String docId, DocDone callback) {
        List<ObjectNode> entities = objectList(parsed.get("entities"));
        List<ObjectNode> relations = objectList(parsed.get("relations"));
        int discarded = parsed.path("discardedTypeItems").asInt(0);
        synchronized (state) {
            state.rawEntities.addAll(entities);
            state.rawRelations.addAll(relations);
            state.discardedTypeItems += discarded;
        }
        // ⚠ Node 的 onDocDone 在 try 里面 ⇒ 回调自己抛也会触发「歇 2s 重试一次」，照抄
        if (callback != null) {
            callback.onDocDone(docId, entities, relations);
        }
    }

    private static void addFailedDoc(ResumableState state, JsonNode idNode, String error) {
        ObjectNode failure = Json.obj();
        // Node: `{id: doc.id, error: …}`——doc.id 缺失时 JSON.stringify 会**省掉** id 键
        if (idNode != null) {
            failure.set("id", idNode);
        }
        failure.put("error", error);
        synchronized (state) {
            state.failedDocs.add(failure);
        }
    }

    /** gleaning 全阶段：算待扫块 → checkpoint 复用 → 受限并发补抽 → 记 {@code gleanFailed}。 */
    private void glean(List<JsonNode> items, ResumableOptions opts, ResumableState state, int concurrency) {
        Map<String, Integer> entityCountByDoc = new HashMap<>();
        synchronized (state) {
            for (ObjectNode entity : state.rawEntities) {
                entityCountByDoc.merge(jsStr(entity.get("sourceDoc")), 1, Integer::sum);
            }
        }
        List<JsonNode> gleanDocs = new ArrayList<>();
        for (JsonNode doc : items) {
            if (entityCountByDoc.getOrDefault(jsStr(doc == null ? null : doc.get("id")), 0)
                    < GLEAN_ENTITY_THRESHOLD) {
                gleanDocs.add(doc);
            }
        }
        if (gleanDocs.isEmpty()) {
            return;
        }
        JsonNode gleaned = opts.gleaned();
        List<JsonNode> toGlean = new ArrayList<>();
        for (JsonNode doc : gleanDocs) {
            if (!truthy(gleaned == null ? null : gleaned.get(jsStr(doc == null ? null : doc.get("id"))))) {
                toGlean.add(doc);
            }
        }
        if (opts.gleanStart() != null) {
            opts.gleanStart().onGleanStart(gleanDocs.size());
        }
        Set<String> existingKeys = new LinkedHashSet<>();
        Set<String> existingRelKeys = new LinkedHashSet<>();
        synchronized (state) {
            for (ObjectNode entity : state.rawEntities) {
                existingKeys.add(entityKey(entity));
            }
            for (ObjectNode relation : state.rawRelations) {
                existingRelKeys.add(resumableRelationKey(relation));
            }
        }
        // checkpoint 命中的 glean 块直接复用（续跑不重烧），且**要**触发 onGleanDone
        for (JsonNode doc : gleanDocs) {
            String docId = jsStr(doc == null ? null : doc.get("id"));
            JsonNode hit = gleaned == null ? null : gleaned.get(docId);
            if (!truthy(hit)) {
                continue;
            }
            List<ObjectNode> entities = objectList(hit.get("entities"));
            List<ObjectNode> relations = objectList(hit.get("relations"));
            mergeGleanResults(state, existingKeys, existingRelKeys, entities, relations);
            if (opts.gleanDone() != null) {
                opts.gleanDone().onGleanDone(docId, entities, relations);
            }
        }
        AtomicInteger gleanFailed = new AtomicInteger(0);
        AtomicInteger gleanNext = new AtomicInteger(0);
        Runnable gleanWorker = () -> {
            int index;
            while ((index = gleanNext.getAndIncrement()) < toGlean.size()) {
                JsonNode gdoc = toGlean.get(index);
                try {
                    List<JsonNode> batch = Collections.singletonList(gdoc);
                    List<ObjectNode> context;
                    synchronized (state) {
                        context = new ArrayList<>(state.rawEntities);
                    }
                    String prompt = buildExtractionPrompt(batch, true, arrayOf(context));
                    ObjectNode parsed = parseLlmOutput(callLlm(prompt, extractionSystemPrompt()), batch);
                    // gleaning 失败（含 parseError）只计数：首抽已成功，不进 failedDocs、不重试
                    if (truthy(parsed.get("parseError"))) {
                        gleanFailed.incrementAndGet();
                        continue;
                    }
                    List<ObjectNode> entities = objectList(parsed.get("entities"));
                    List<ObjectNode> relations = objectList(parsed.get("relations"));
                    synchronized (state) {
                        state.discardedTypeItems += parsed.path("discardedTypeItems").asInt(0);
                    }
                    mergeGleanResults(state, existingKeys, existingRelKeys, entities, relations);
                    if (opts.gleanDone() != null) {
                        opts.gleanDone().onGleanDone(jsStr(gdoc == null ? null : gdoc.get("id")),
                                entities, relations);
                    }
                } catch (RuntimeException error) {
                    gleanFailed.incrementAndGet();
                }
            }
        };
        runWorkers(toGlean.size(), concurrency, gleanWorker);
        synchronized (state) {
            state.gleanFailed = gleanFailed.get();
        }
    }

    private void mergeGleanResults(ResumableState state, Set<String> existingKeys,
                                   Set<String> existingRelKeys, List<ObjectNode> entities,
                                   List<ObjectNode> relations) {
        synchronized (state) {
            for (ObjectNode entity : entities) {
                if (existingKeys.add(entityKey(entity))) {
                    state.rawEntities.add(entity);
                }
            }
            for (ObjectNode relation : relations) {
                if (existingRelKeys.add(resumableRelationKey(relation))) {
                    state.rawRelations.add(relation);
                }
            }
        }
    }

    /**
     * 起 {@code concurrency} 个 worker 拉同一个下标游标（Node 的 {@code Promise.all(workers)}）。
     *
     * <p>未注入 {@link Executor} 时自建一次性线程池并在退出时 {@code shutdown}——
     * 池的生命周期就是这一次抽取，不留常驻线程给宿主。注入直接执行器（{@code Runnable::run}）时
     * worker 逐个跑到底，于是<b>调用顺序 = doc 下标序</b>，与 Node 的假 LLM 调度一致。
     */
    private void runWorkers(int total, int concurrency, Runnable worker) {
        if (total <= 0) {
            return;
        }
        ExecutorService owned = null;
        Executor runOn = executor;
        if (runOn == null) {
            owned = Executors.newFixedThreadPool(concurrency);
            runOn = owned;
        }
        try {
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (int w = 0; w < concurrency; w += 1) {
                futures.add(CompletableFuture.runAsync(worker, runOn));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        } catch (java.util.concurrent.CompletionException wrapper) {
            // Node 的 Promise.all 会把 worker 的 rejection 原样抛出来，不套一层
            if (wrapper.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw wrapper;
        } finally {
            if (owned != null) {
                owned.shutdown();
            }
        }
    }

    /** {@code extractFromDocsResumable} 的可变累积态：Node 靠 JS 单线程免锁，Java 侧一律上锁。 */
    private static final class ResumableState {
        private final List<ObjectNode> rawEntities = new ArrayList<>();
        private final List<ObjectNode> rawRelations = new ArrayList<>();
        private final List<ObjectNode> failedDocs = new ArrayList<>();
        private int resumed;
        private int discardedTypeItems;
        private int gleanFailed;
    }

    /**
     * JS: {@code _discoverCrossChunkRelations(resolvedEntities, existingRelations, docs)}——
     * 分块抽取后对已消解的实体做一次<b>全局关系补抽</b>。
     *
     * <p>三处必须照抄的口径：
     * <ul>
     *   <li><b>去重键是 {@code src::type::tgt}（源与小写、类型原样）</b>，与
     *       {@code _detectAndResolveConflicts} 的 {@code src::tgt::type} <b>不是同一套</b>（台账 #189）；</li>
     *   <li><b>端点校验是 {@code e.name === r.source} 严格相等</b>，不归一、不 trim——
     *       模型把「账户 」写成「账户」就整条丢掉；</li>
     *   <li>回包<b>先抠 {@code obj.relations || obj.relation || []}</b>，再拼成
     *       {@code '{"entities":[],"relations":' + … + '}'} 交给 {@code _parseExtractionResult(…, [])}
     *       ⇒ 空 batch 让 {@code _coerceRelation} 的 {@code sourceDoc} 落成 {@code ''}。</li>
     * </ul>
     *
     * <p>整段包在 try 里：<b>失败非致命</b>，只记一行日志然后返回空表。
     */
    public List<ObjectNode> discoverCrossChunkRelations(List<ObjectNode> resolvedEntities,
                                                        List<ObjectNode> existingRelations,
                                                        List<JsonNode> docs) {
        List<ObjectNode> empty = new ArrayList<>();
        if (resolvedEntities == null || resolvedEntities.size() < 2) {
            return empty;
        }
        if (!llmConfigured()) {
            return empty;
        }
        List<ObjectNode> relations = existingRelations == null ? List.of() : existingRelations;

        // 按 sourceDoc 分组（sourceDoc 可能是逗号拼接的多块）
        Map<String, List<ObjectNode>> byDoc = new LinkedHashMap<>();
        for (ObjectNode entity : resolvedEntities) {
            for (String docId : commaSegments(orEmpty(entity.get("sourceDoc")))) {
                byDoc.computeIfAbsent(docId, key -> new ArrayList<>()).add(entity);
            }
        }
        List<String> docIds = jsKeys(byDoc);
        if (docIds.size() < 2) {
            return empty;   // 单块无需跨块发现
        }

        Set<String> existingKeys = new LinkedHashSet<>();
        for (ObjectNode relation : relations) {
            existingKeys.add(crossChunkKey(relation.get("source"), relation.get("type"), relation.get("target")));
        }

        List<String> entityLines = new ArrayList<>();
        for (String docId : docIds) {
            List<ObjectNode> ents = byDoc.get(docId);
            entityLines.add("段落 (" + docTitle(docs, docId) + "):");
            for (int i = 0; i < Math.min(ents.size(), CROSS_CHUNK_ENTITY_CAP); i += 1) {
                ObjectNode entity = ents.get(i);
                entityLines.add("  - " + jsStr(entity.get("name")) + " (" + jsStr(entity.get("type")) + ")");
            }
        }
        List<String> relLines = new ArrayList<>();
        for (int i = 0; i < Math.min(relations.size(), CROSS_CHUNK_RELATION_CAP); i += 1) {
            ObjectNode relation = relations.get(i);
            relLines.add("  " + jsStr(relation.get("source")) + " -> " + jsStr(relation.get("target"))
                    + " (" + jsStr(relation.get("type")) + ")");
        }
        List<String> typeNames = fieldNames(relationTypes);
        StringBuilder relationTypesDesc = new StringBuilder();
        for (int i = 0; i < typeNames.size(); i += 1) {
            if (i > 0) {
                relationTypesDesc.append('\n');
            }
            relationTypesDesc.append("- ").append(typeNames.get(i)).append(": ")
                    .append(jsStr(relationTypes.get(typeNames.get(i)).get("desc")));
        }
        String prompt = "以下实体从同一文档的不同段落中分别抽取。由于分块处理，跨段落实体间的关系可能遗漏。"
                + "请基于实体语义和文档上下文，识别跨段落之间可能存在但未被抽取的关系。\n\n"
                + "实体列表（按来源段落分组）：\n" + String.join("\n", entityLines) + "\n\n"
                + "已有关系（不要重复输出这些）：\n"
                + (relLines.isEmpty() ? "  (无)" : String.join("\n", relLines)) + "\n\n"
                + "可用关系类型:\n" + relationTypesDesc + "\n\n"
                + "请只输出跨段落的新关系（source 和 target 来自不同段落），严格按以下 JSON 格式输出（不要输出其他内容）:\n"
                + "{\n"
                + "  \"relations\": [\n"
                + "    {\"source\": \"源实体名称\", \"type\": \"" + String.join("|", typeNames)
                + "\", \"target\": \"目标实体名称\", \"confidence\": 0.8}\n"
                + "  ]\n"
                + "}";

        try {
            String llmOut = callLlm(prompt, extractionSystemPrompt());
            ObjectNode parsed = parseExtractionResult(
                    "{\"entities\":[],\"relations\":" + relationsArrayJson(llmOut) + "}", List.of());
            List<ObjectNode> newRelations = new ArrayList<>();
            for (ObjectNode relation : objectList(parsed.get("relations"))) {
                String key = crossChunkKey(relation.get("source"), relation.get("type"), relation.get("target"));
                if (!existingKeys.add(key)) {
                    continue;
                }
                boolean sourceExists = false;
                boolean targetExists = false;
                for (ObjectNode entity : resolvedEntities) {
                    if (jsStrictEquals(entity.get("name"), relation.get("source"))) {
                        sourceExists = true;
                    }
                    if (jsStrictEquals(entity.get("name"), relation.get("target"))) {
                        targetExists = true;
                    }
                }
                if (sourceExists && targetExists
                        && !jsStrictEquals(relation.get("source"), relation.get("target"))) {
                    newRelations.add(relation);
                }
            }
            if (!newRelations.isEmpty()) {
                logger.debug("跨块关系发现：新增跨块关系",
                        AppLog.fields().put("added", newRelations.size()).build());
            }
            return newRelations;
        } catch (RuntimeException error) {
            logger.warn("跨块关系发现失败（非致命，跳过）", error);
            return new ArrayList<>();
        }
    }

    /**
     * 从模型回包里抠出关系数组的 JSON 串（{@code _discoverCrossChunkRelations} 里那个内联 IIFE）。
     *
     * <p>⚠ 任何解析失败都折成 {@code "[]"}——这一步<b>不</b>抛，抛的是外层 {@code _callLLM}
     * 或后续 {@code _parseExtractionResult}。
     */
    private static String relationsArrayJson(String llmOut) {
        if (llmOut == null) {
            // Node: llmOut.match(...) 在 undefined 上抛 TypeError，被外层 catch 记成「跨块关系发现失败」
            throw new LlmCallException("TypeError",
                    "Cannot read properties of undefined (reading 'match')");
        }
        String jsonStr = llmOut;
        Matcher fenced = FENCED_JSON.matcher(jsonStr);
        if (fenced.find()) {
            jsonStr = JsonValues.jsTrim(fenced.group(1));
        }
        int start = jsonStr.indexOf('{');
        int end = jsonStr.lastIndexOf('}');
        if (start >= 0 && end > start) {
            jsonStr = jsonStr.substring(start, end + 1);
        }
        try {
            JsonNode obj = Json.parseStrict(jsonStr);
            if (obj == null || obj.isNull() || obj.isMissingNode()) {
                // Node: obj.relations 在 null 上抛 TypeError ⇒ 落到 catch 返回 '[]'
                throw new IllegalArgumentException("Cannot read properties of null (reading 'relations')");
            }
            JsonNode relations = obj.get("relations");
            if (!truthy(relations)) {
                relations = obj.get("relation");
            }
            if (!truthy(relations)) {
                return "[]";
            }
            return Json.stringify(relations);
        } catch (RuntimeException error) {
            return "[]";
        }
    }

    /** {@code (src || '').toLowerCase() + '::' + (type || '') + '::' + (tgt || '').toLowerCase()}。 */
    private static String crossChunkKey(JsonNode source, JsonNode type, JsonNode target) {
        return orEmpty(source).toLowerCase(Locale.ROOT) + "::" + orEmpty(type)
                + "::" + orEmpty(target).toLowerCase(Locale.ROOT);
    }

    /** {@code (docs.find(d => d.id === did) || {}).title || did}。 */
    private static String docTitle(List<JsonNode> docs, String docId) {
        if (docs != null) {
            for (JsonNode doc : docs) {
                if (doc != null && jsStrictEquals(doc.get("id"), TextNode.valueOf(docId))) {
                    String title = orEmpty(doc.get("title"));
                    return title.isEmpty() ? docId : title;
                }
            }
        }
        return docId;
    }

    /** {@code s.split(',').map(x => x.trim()).filter(Boolean)}。 */
    private static List<String> commaSegments(String text) {
        List<String> parts = new ArrayList<>();
        for (String part : text.split(",", -1)) {
            String trimmed = JsonValues.jsTrim(part);
            if (!trimmed.isEmpty()) {
                parts.add(trimmed);
            }
        }
        return parts;
    }

    /**
     * JS: {@code _repairOrphansAndGaps(entities, relations)}——LLM 孤儿修复 + 确定性 ROOT 兜底。
     *
     * <p>质检前置的一步：源数据「菜单路径」为空的行确定性无解，只能由 LLM 判断挂靠并补
     * {@code scope_in}。五步：
     * <ol>
     *   <li><b>收集</b>：孤儿（零关系）+ 缺口实体（有关系但 {@code scope_in} 空），两者都排除 ROOT；</li>
     *   <li><b>候选父级</b>：{@code relationTypes.has_child.source_types} 去掉 ROOT；
     *       schema 没声明就回落 {@code ['CATEGORY','DOMAIN']}。<b>有孤儿但无候选父级 ⇒
     *       整段 LLM 修复跳过</b>（{@code skipLlmRepair}），但第 5 步兜底照跑；</li>
     *   <li><b>类型索引</b>：{@code typeByNorm} 是 parents 先、entities 后且<b>首见优先</b>；
     *       {@code parentNorms} 只有 parents 且<b>末个覆盖</b>——两套口径，别统一；</li>
     *   <li><b>分批 LLM 修复</b>（A+B 混合 ≤30/批）。挂靠要过三关：父级在候选名单里、
     *       {@code allowHasChild(pType, oType)} 合法、实体确为孤儿（B 类即使输出了 parent 也不挂）。
     *       {@code scope_in} 只补空缺，A/B 通用；</li>
     *   <li><b>确定性兜底</b>：修复后仍零关系的长尾实体挂 ROOT，剩余 &gt; 10 就保守不挂。
     *       entities 里没有 ROOT 实体时<b>注入占位 ROOT</b>（{@code sourceDoc: 'root-fallback'}）。</li>
     * </ol>
     *
     * <p>⚠ 就地改写：往传入的 {@code relations} push 边、往 {@code entities} push 占位 ROOT、
     * 往 {@code target.fields} 写 {@code scope_in}；<b>返回的就是传入的那个 relations 引用</b>。
     *
     * <p>⚠ 挂靠边的 {@code source} 是 {@code String(rp.parent)}——<b>LLM 的原串</b>，
     * 不是归一后的候选父级名；键序 {@code source,target,type,sourceDoc,confidence}
     * （与 {@code _coerceRelation} 的 {@code source,type,target,…} 顺序不同）。
     */
    public List<ObjectNode> repairOrphansAndGaps(List<ObjectNode> entities, List<ObjectNode> relations) {
        if (!llmConfigured()) {
            return relations;
        }
        List<ObjectNode> items = entities == null ? List.of() : entities;

        // 1) 收集：孤儿（零关系）+ 缺口实体（有关系但 scope_in 空），排除 ROOT（根由 starter 提供）
        Map<String, Integer> degree = degreeOf(relations);
        List<ObjectNode> orphans = new ArrayList<>();
        List<ObjectNode> gaps = new ArrayList<>();
        for (ObjectNode entity : items) {
            if (entity == null || !truthy(entity.get("name")) || "ROOT".equals(typeOf(entity))) {
                continue;
            }
            Integer hits = degree.get(jsStr(entity.get("name")));
            if (hits == null) {
                orphans.add(entity);
            } else if (!hasScopeIn(entity)) {
                gaps.add(entity);
            }
        }
        if (orphans.isEmpty() && gaps.isEmpty()) {
            return relations;
        }

        // 2) 候选父级：has_child 的合法源头（去掉 ROOT）；schema 没声明就回落 CATEGORY/DOMAIN
        JsonNode hasChild = truthy(relationTypes.get("has_child")) ? relationTypes.get("has_child") : Json.obj();
        JsonNode sourceTypes = hasChild.get("source_types");
        List<JsonNode> parentTypes = new ArrayList<>();
        if (truthy(sourceTypes) && jsLength(sourceTypes) > 0d) {
            for (JsonNode type : sourceTypes) {
                if (!jsStrictEquals(type, TextNode.valueOf("ROOT"))) {
                    parentTypes.add(type);
                }
            }
        }
        if (parentTypes.isEmpty()) {
            parentTypes.add(TextNode.valueOf("CATEGORY"));
            parentTypes.add(TextNode.valueOf("DOMAIN"));
        }
        List<ObjectNode> parents = new ArrayList<>();
        for (ObjectNode entity : items) {
            if (entity == null || !truthy(entity.get("name"))) {
                continue;
            }
            for (JsonNode type : parentTypes) {
                if (jsStrictEquals(type, entity.get("type"))) {
                    parents.add(entity);
                    break;
                }
            }
        }
        // 有孤儿要挂但无合法父级 ⇒ 跳过 LLM 修复（gaps 也无从标注），但仍走第 5 步 ROOT 兜底
        boolean skipLlmRepair = !orphans.isEmpty() && parents.isEmpty();

        // 3) 类型索引（校验 LLM 挂靠用）：typeByNorm 首见优先，parentNorms 末个覆盖
        Map<String, JsonNode> typeByNorm = new LinkedHashMap<>();
        Map<String, JsonNode> parentNorms = new LinkedHashMap<>();
        Set<String> orphanSet = new LinkedHashSet<>();
        for (ObjectNode entity : parents) {
            String norm = normalizeEntityName(entity.get("name"));
            if (!norm.isEmpty() && !truthy(typeByNorm.get(norm))) {
                typeByNorm.put(norm, entity.get("type"));
            }
        }
        for (ObjectNode entity : items) {
            if (entity != null && truthy(entity.get("name"))) {
                String norm = normalizeEntityName(entity.get("name"));
                if (!norm.isEmpty() && !truthy(typeByNorm.get(norm))) {
                    typeByNorm.put(norm, entity.get("type"));
                }
            }
        }
        for (ObjectNode entity : parents) {
            parentNorms.put(normalizeEntityName(entity.get("name")), entity.get("type"));
        }
        for (ObjectNode entity : orphans) {
            orphanSet.add(normalizeEntityName(entity.get("name")));
        }

        // 4) 分批 LLM 修复（A+B 混合 ≤30/批，防 prompt 过长）
        List<ObjectNode> targets = new ArrayList<>(orphans);
        targets.addAll(gaps);
        List<String> parentLines = new ArrayList<>();
        for (ObjectNode entity : parents) {
            parentLines.add(jsStr(entity.get("name")));
        }
        int attached = 0;
        int filled = 0;
        if (!skipLlmRepair) {
            for (int b = 0; b < targets.size(); b += REPAIR_BATCH) {
                List<ObjectNode> batch = targets.subList(b, Math.min(b + REPAIR_BATCH, targets.size()));
                List<String> aLines = new ArrayList<>();
                List<String> bLines = new ArrayList<>();
                for (ObjectNode entity : batch) {
                    String desc = slice(orEmpty(entity.get("description")), REPAIR_DESC_LIMIT);
                    String line = "- " + jsStr(entity.get("name")) + "（" + jsStr(entity.get("type")) + "）"
                            + (desc.isEmpty() ? "" : "：" + desc);
                    if (orphanSet.contains(normalizeEntityName(entity.get("name")))) {
                        aLines.add(line);
                    } else {
                        bLines.add(line);
                    }
                }
                String prompt = "以下实体从功能知识库中抽取，分两类处理：\n\n"
                        + "A类·待挂靠（层级路径为空，无归属关系）：请为每个选择最合适的上级分类"
                        + "（必须从候选列表中选），并推断功能领域标签。\n"
                        + (aLines.isEmpty() ? "(无)" : String.join("\n", aLines)) + "\n\n"
                        + "B类·仅补标签（已有归属关系，但所属功能领域为空）：只需推断功能领域标签"
                        + "（scope_in，1~4 个），parent 留空。\n"
                        + (bLines.isEmpty() ? "(无)" : String.join("\n", bLines)) + "\n\n"
                        + "候选上级分类（仅 A 类使用）：\n"
                        + (parentLines.isEmpty() ? "(无)" : String.join("、", parentLines)) + "\n\n"
                        + "严格按以下 JSON 格式输出（不要输出其他内容）：\n"
                        + "{\"repairs\":[{\"name\":\"实体名\",\"parent\":\"上级分类名（B类留空）\","
                        + "\"scope_in\":[\"标签\"]}]}";
                try {
                    String llmOut = callLlm(prompt, extractionSystemPrompt());
                    JsonNode obj = repairPayload(llmOut);
                    if (obj == null) {
                        continue;
                    }
                    JsonNode repairs = obj.get("repairs");
                    if (!truthy(repairs)) {
                        repairs = obj.get("repair");
                    }
                    if (!truthy(repairs)) {
                        repairs = Json.arr();
                    }
                    if (!repairs.isArray()) {
                        continue;
                    }
                    for (JsonNode repair : repairs) {
                        if (!truthy(repair) || !truthy(repair.get("name"))) {
                            continue;
                        }
                        String oNorm = normalizeEntityName(repair.get("name"));
                        if (oNorm.isEmpty()) {
                            continue;
                        }
                        ObjectNode target = null;
                        for (ObjectNode candidate : batch) {
                            if (normalizeEntityName(candidate.get("name")).equals(oNorm)) {
                                target = candidate;
                                break;
                            }
                        }
                        if (target == null) {
                            continue;
                        }
                        JsonNode parent = repair.get("parent");
                        // A 类挂靠：父级在候选名单 + 端点组合合法 + 实体确为孤儿
                        if (orphanSet.contains(oNorm) && truthy(parent)) {
                            String pNorm = normalizeEntityName(parent);
                            JsonNode pType = parentNorms.get(pNorm);
                            if (pType != null) {
                                JsonNode oType = typeByNorm.get(oNorm);
                                if (truthy(oType) && allowHasChild(hasChild.get("source_types"),
                                        hasChild.get("target_types"), pType, oType)) {
                                    ObjectNode edge = Json.obj();
                                    edge.put("source", jsStr(parent));
                                    edge.put("target", jsStr(target.get("name")));
                                    edge.put("type", "has_child");
                                    edge.put("sourceDoc", ORPHAN_REPAIR_DOC);
                                    Json.putNumber(edge, "confidence", 0.75);
                                    relations.add(edge);
                                    attached += 1;
                                }
                            }
                        }
                        // scope_in 填充（A/B 两类通用）：只补空缺
                        JsonNode scopeIn = repair.get("scope_in");
                        if (scopeIn != null && scopeIn.isArray() && scopeIn.size() > 0 && !hasScopeIn(target)) {
                            List<String> tags = new ArrayList<>();
                            for (JsonNode tag : scopeIn) {
                                String trimmed = JsonValues.jsTrim(jsStr(tag));
                                if (!trimmed.isEmpty()) {
                                    tags.add(trimmed);
                                }
                                if (tags.size() == SCOPE_TAG_LIMIT) {
                                    break;
                                }
                            }
                            if (!tags.isEmpty()) {
                                ensureFields(target).set("scope_in", stringArray(tags));
                                filled += 1;
                            }
                        }
                    }
                } catch (RuntimeException error) {
                    logger.warn("LLM 孤儿修复批次失败（非致命，跳过）", AppLog.fields()
                            .put("batch", b / REPAIR_BATCH + 1)
                            .error("error", error)
                            .build());
                }
            }
        }

        // 5) 确定性兜底：修复后仍零关系的长尾实体挂 ROOT（「待分类」语义），孤儿彻底清零。
        //    剩余 >10 说明 LLM 批次异常，保守不挂（避免大规模误挂污染图）。
        ObjectNode rootEnt = null;
        for (ObjectNode entity : items) {
            if (entity != null && "ROOT".equals(typeOf(entity)) && truthy(entity.get("name"))) {
                rootEnt = entity;
                break;
            }
        }
        if (rootEnt != null || rootTitle != null) {
            Map<String, Integer> degree2 = degreeOf(relations);
            List<ObjectNode> remaining = new ArrayList<>();
            for (ObjectNode entity : items) {
                if (entity == null || !truthy(entity.get("name")) || "ROOT".equals(typeOf(entity))) {
                    continue;
                }
                if (!degree2.containsKey(jsStr(entity.get("name")))) {
                    remaining.add(entity);
                }
            }
            if (!remaining.isEmpty() && remaining.size() <= ROOT_FALLBACK_LIMIT) {
                if (rootEnt == null) {
                    rootEnt = Json.obj();
                    rootEnt.put("name", rootTitle);
                    rootEnt.put("type", "ROOT");
                    rootEnt.put("description", "模板预置根");
                    rootEnt.put("sourceDoc", "root-fallback");
                    Json.putNumber(rootEnt, "confidence", 1d);
                    // ⚠ 就地 push 进调用方的 entities：合并阶段的 enforceSingleRoot 会保留模板
                    //    预置根并降级它，于是边与节点都不丢
                    if (entities != null) {
                        entities.add(rootEnt);
                    }
                }
                String rootName = jsStr(rootEnt.get("name"));
                for (ObjectNode entity : remaining) {
                    ObjectNode edge = Json.obj();
                    edge.put("source", rootName);
                    edge.put("target", jsStr(entity.get("name")));
                    edge.put("type", "has_child");
                    edge.put("sourceDoc", ORPHAN_REPAIR_DOC);
                    Json.putNumber(edge, "confidence", 0.5);
                    relations.add(edge);
                }
                attached += remaining.size();
                logger.debug("孤儿兜底：长尾实体挂到 ROOT（待分类）", AppLog.fields()
                        .put("remaining", remaining.size()).put("root", rootName).build());
            }
        }
        if (attached != 0 || filled != 0) {
            logger.debug("LLM 孤儿修复完成", AppLog.fields()
                    .put("attached", attached).put("filledScopeIn", filled).build());
        }
        return relations;
    }

    /**
     * 剥围栏 + 抠最外层花括号 + {@code JSON.parse}；任一步不成立就返回 {@code null}
     * （Node 是 {@code continue} 跳过本批）。
     *
     * <p>⚠ {@code llmOut} 为 {@code null} 时抛 TypeError，由外层 catch 记成「第 N 批失败」——
     * 与 {@code continue} 是两条不同的支路（日志文案不同）。
     */
    private static JsonNode repairPayload(String llmOut) {
        if (llmOut == null) {
            throw new LlmCallException("TypeError",
                    "Cannot read properties of undefined (reading 'match')");
        }
        String jsonStr = llmOut;
        Matcher fenced = FENCED_JSON.matcher(jsonStr);
        if (fenced.find()) {
            jsonStr = JsonValues.jsTrim(fenced.group(1));
        }
        int start = jsonStr.indexOf('{');
        int end = jsonStr.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        JsonNode obj = Json.parseStrict(jsonStr.substring(start, end + 1));
        if (obj == null || obj.isNull() || obj.isMissingNode()) {
            throw new LlmCallException("TypeError",
                    "Cannot read properties of null (reading 'repairs')");
        }
        return obj;
    }

    /**
     * {@code degree[r.source] / degree[r.target]} 计数；source 或 target 为假值的边<b>整条跳过</b>
     * （于是 {@code {source:'甲', target:''}} 不会给「甲」记一度）。
     */
    private static Map<String, Integer> degreeOf(List<ObjectNode> relations) {
        Map<String, Integer> degree = new LinkedHashMap<>();
        for (ObjectNode relation : relations == null ? List.<ObjectNode>of() : relations) {
            if (relation == null || !truthy(relation.get("source")) || !truthy(relation.get("target"))) {
                continue;
            }
            degree.merge(jsStr(relation.get("source")), 1, Integer::sum);
            degree.merge(jsStr(relation.get("target")), 1, Integer::sum);
        }
        return degree;
    }

    /** {@code e.fields && Array.isArray(e.fields.scope_in) && e.fields.scope_in.length > 0}。 */
    private static boolean hasScopeIn(ObjectNode entity) {
        JsonNode fields = entity.get("fields");
        if (!truthy(fields)) {
            return false;
        }
        JsonNode scope = fields.get("scope_in");
        return scope != null && scope.isArray() && scope.size() > 0;
    }

    /** {@code (e.name || '') + '::' + (e.type || '')}。 */
    private static String entityKey(ObjectNode entity) {
        return orEmpty(entity.get("name")) + "::" + orEmpty(entity.get("type"));
    }

    /** {@code extractFromDocsResumable} 的 gleaning 关系去重键：{@code (r.source||'')+'::'+…}。 */
    private static String resumableRelationKey(ObjectNode relation) {
        return orEmpty(relation.get("source")) + "::" + orEmpty(relation.get("type"))
                + "::" + orEmpty(relation.get("target"));
    }

    private static ArrayNode stringArray(List<String> items) {
        ArrayNode array = Json.arr();
        items.forEach(array::add);
        return array;
    }

    private static int size(JsonNode array) {
        return array == null ? 0 : array.size();
    }

    /** JS 的 {@code String((e && e.message) || e)}——message 为假值时退化成 {@code "Error"} / {@code "TypeError"}。 */
    private static String jsErrorMessageOf(Throwable error) {
        String message = error.getMessage();
        if (message != null && !message.isEmpty()) {
            return message;
        }
        return error instanceof LlmCallException ? ((LlmCallException) error).jsName() : "Error";
    }
}

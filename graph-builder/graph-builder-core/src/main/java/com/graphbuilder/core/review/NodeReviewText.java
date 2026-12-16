package com.graphbuilder.core.review;

/**
 * {@code POST /api/graph-builder/tools/node-review} 的**全部文案常量**。
 *
 * <p><b>本文件由 {@code parity/emit-nodereview-text.py} 从 Node 源机械抽取生成，不要手改</b>：
 * 改文案请改 {@code routes/graph-builder-tools.js} 后重跑生成器
 * （{@code python3 parity/emit-nodereview-text.py --node-repo=<path>}）。
 * 手抄这些逐字中文（35 行审核要求 + 模板字段定义 + 上下文行 + 四条错误文案）
 * 只要错一个全角标点，golden 就会红得毫无信息量——与批次 3C-2 的
 * {@code emit-generate-prompt.py} 同一条纪律。
 *
 * <p>逻辑在 {@link NodeReview}，本类只有常量。
 */
public final class NodeReviewText {

    private NodeReviewText() {
    }

    // ── 模型调用 ──
    /** Node: 三段字符串相加的 system prompt（逐字）。 */
    public static final String SYSTEM_PROMPT = "你是银行业务知识图谱审核专家。你的审核目标是：确保每个图谱节点/边的字段内容能够最大化意图识别精度。审核意见必须用业务人员能理解的通俗语言表达。输出严格 JSON，不输出任何解释文字或 markdown 标记。";
    /** Node: {@code callLLMJson(prompt, systemPrompt, { maxTokens: 12000 })}。 */
    public static final int MAX_TOKENS = 12000;

    // ── 元素归一 ──
    /** {@code element.kind} 严格等于此值才走边通道（{@code 'EDGE'} 大写不算）。 */
    public static final String KIND_EDGE = "edge";
    /** {@code String(element.kind || 'node')} 的回落值。 */
    public static final String KIND_DEFAULT = "node";

    // ── 回包剥壳（Node 的两个 replace 依次执行，正则源逐字照抄）──
    /** Node 的第一个 replace：「```json 后跟任意空白」（全局、{@code i} 折成 {@link java.util.regex.Pattern#CASE_INSENSITIVE}）。 */
    public static final String FENCE_JSON = "```json\\s*";
    /** Node 的第二个 replace：「``` 后跟任意空白」（全局、无 {@code i} ⇒ 大小写敏感）。 */
    public static final String FENCE = "```\\s*";

    // ── prompt 骨架 ──
    /** 分隔线：43 个 U+2550（长度必须与 Node 逐字一致）。 */
    public static final String RULE = "═══════════════════════════════════════════";
    /** 首行前缀，后面接「边」或「节点」。 */
    public static final String TITLE_PREFIX = "请逐字段审核以下图谱";
    /** {@code kind === 'edge'} 时用。 */
    public static final String TITLE_EDGE = "边";
    /** 其余一切 kind（含 {@code 'EDGE'} 大写）都用「节点」。 */
    public static final String TITLE_NODE = "节点";
    /** 首行后缀。 */
    public static final String TITLE_SUFFIX = "的字段内容质量。";
    /** 上下文小节标题。 */
    public static final String SECTION_CONTEXT = "当前审核元素上下文";
    /** 字段内容小节标题。 */
    public static final String SECTION_FIELDS = "字段内容：";
    /** 审核要求小节标题。 */
    public static final String SECTION_REQUIRE = "审核要求";
    /** 两条分支共用的「1. 逐一检查…」与五类问题类型（6 行）。 */
    public static final String[] REQUIRE_COMMON = {
            "1. 逐一检查每个字段的内容质量，关注以下问题类型：",
            "   - missing（缺失）：必填字段为空或仅有占位符",
            "   - incomplete（不完整）：内容过于简短或缺少关键信息",
            "   - inaccurate（不准确）：内容与银行业务常识不符或存在事实错误",
            "   - inconsistent（不一致）：字段之间互相矛盾",
            "   - style（规范）：命名不规范、用词不专业、格式不符合字段说明中的要求",
    };
    /** {@code kind === 'edge'} 分支追加的 14 行（编号 2–10）。 */
    public static final String[] EDGE_RULES = {
            "2. 【边类型语义合理性】检查边的类型与端点节点类型是否匹配：",
            "   - has_child：父→子，端点应为 DOMAIN/CATEGORY/LEAF 层级关系",
            "   - same_as：双向，端点应为同层级同语义的不同表达",
            "   - confusable_with：双向，端点应为语义相近但需区分的不同意图",
            "   - related_to：双向，端点应有关联但非层级非同义",
            "   - 若边类型与端点关系不匹配，应标记 inaccurate",
            "3. 【边方向正确性】has_child 等有向边的 source/target 是否正确（父在 source，子在 target）",
            "4. 【边标签命名规范】边的 label/properties 描述是否准确概括两端关系",
            "5. 【边语义必要性】该边是否确实需要存在（冗余边应标记 style 并建议删除）",
            "6. 只对有问题的字段给出审核意见，没有问题的字段不要输出",
            "7. issue 要简明说明问题所在",
            "8. newValue 必须是该字段修改后的完整新值，用户点击采纳后会直接替换",
            "9. newValue 不能与当前字段值相同",
            "10. 如果没有发现问题，输出：{\"reviews\":[]}",
    };
    /** 非 edge 分支追加的 15 行（编号 2–8）。 */
    public static final String[] NODE_RULES = {
            "2. 【描述质量审核】description 字段必须包含四要素：",
            "   - 用户角色（谁用）+触发场景（什么时候用）+功能边界（包含/不包含什么）+产出结果（得到什么）",
            "   - 缺少功能边界应标记 incomplete（功能边界决定相邻意图区分度，直接影响语义召回精确率）",
            "   - 描述为通用模板套话应标记 incomplete",
            "3. 【别名维度覆盖审核】aliases/utterance_view 字段必须覆盖四个维度，每个维度至少1条：",
            "   - 直接说法（查X/看X/搜X）——用户最直白的表达",
            "   - 口语化变体（还有多少/剩多少/有没有）——日常口语习惯",
            "   - 场景化表达（工资到账没/退款到了没）——带具体业务场景",
            "   - 操作型表达（怎么查/在哪里看/如何办理）——引导型问句",
            "   - 若≥2个维度缺失，应标记 incomplete 并按缺失维度补充",
            "4. 只对有问题的字段给出审核意见，没有问题的字段不要输出",
            "5. issue 要简明说明问题所在",
            "6. newValue 必须是该字段修改后的完整新值，用户点击采纳后会直接替换",
            "7. newValue 不能与当前字段值相同",
            "8. 如果没有发现问题，输出：{\"reviews\":[]}",
    };
    /** 结尾三行：空行 + 「输出格式…」+ 严格 JSON 样例（含 {@code missing|incomplete|…} 竖线）。 */
    public static final String[] PROMPT_TAIL = {
            "",
            "输出格式（严格 JSON，不要 markdown 代码块）：",
            "{\"reviews\":[{\"field\":\"字段key\",\"issueType\":\"missing|incomplete|inaccurate|inconsistent|style\",\"issue\":\"问题描述\",\"suggestion\":\"修改说明\",\"newValue\":\"该字段修改后的完整新值\",\"severity\":\"error|warning|info\"}]}",
    };

    // ── 模板字段定义（buildTemplateFieldSpec）──
    /** 「模板字段定义（」，后面接 label 或 type。 */
    public static final String SPEC_HEADER_PREFIX = "模板字段定义（";
    /** 「）：」+ 换行，随后是逐字段行。 */
    public static final String SPEC_HEADER_SUFFIX = "）：\n";
    /** {@code f.required} 为真时。 */
    public static final String SPEC_REQUIRED = "必填";
    /** {@code f.required} 为假时。 */
    public static final String SPEC_OPTIONAL = "可选";
    /** options 非空数组时追加（注意半角冒号 + 空格）。 */
    public static final String SPEC_ENUM_PREFIX = "枚举值: ";
    /** Node: {@code f.options.join('/')}。 */
    public static final String SPEC_ENUM_JOIN = "/";
    /** {@code f.description} 为真时追加（全角分号）。 */
    public static final String SPEC_DESC_PREFIX = "；说明: ";
    /** Node: {@code '- ' + f.key + '（' + (f.label || f.key) + '，' + flags.join('，') + '）' + desc}。 */
    public static final String SPEC_LINE_PREFIX = "- ";
    public static final String SPEC_LINE_OPEN = "（";
    public static final String SPEC_LINE_SEP = "，";
    public static final String SPEC_LINE_CLOSE = "）";

    // ── 字段内容行（buildFieldLines）──
    /** Node: {@code '- ' + key + '：' + (val || '（空）')}。 */
    public static final String FIELD_LINE_PREFIX = "- ";
    /** 键与值之间的全角冒号。 */
    public static final String FIELD_LINE_COLON = "：";
    /** 值为假（含空串）时的占位。 */
    public static final String FIELD_EMPTY = "（空）";
    /** Node: {@code raw.join(', ')}——数组值用「逗号 + 空格」连接。 */
    public static final String FIELD_ARRAY_JOIN = ", ";
    /** {@code fieldKeys} 为空时要排除的键（仅回落分支排除，显式传 raw 仍会审核）。 */
    public static final String RAW_FIELD_KEY = "raw";

    // ── 上下文行 ──
    /** 首段前缀，随后是 kind + " #" + elementId。 */
    public static final String CONTEXT_ID_PREFIX = "当前审核元素：";
    /** kind 与 id 之间（空格 + 半角井号 + 空格）。 */
    public static final String CONTEXT_ID_SEP = " #";
    /** {@code data.name} 为真时追加。 */
    public static final String CONTEXT_NAME = "名称：";
    /** {@code data.description} 为真时追加。 */
    public static final String CONTEXT_DESCRIPTION = "描述：";
    /** {@code data.domain} 为真时追加。 */
    public static final String CONTEXT_DOMAIN = "业务域：";
    /** {@code groupKey} 为真时追加。 */
    public static final String CONTEXT_GROUP = "审核分组：";
    /** {@code element.source && element.target} 时追加。 */
    public static final String CONTEXT_EDGE = "连线：";
    /** source 与 target 之间（空格 + U+2192 + 空格）。 */
    public static final String CONTEXT_ARROW = " → ";
    /** Node: {@code contextParts.join(' | ')}。 */
    public static final String CONTEXT_JOIN = " | ";

    // ── 响应与错误文案（⚠ 这个端点**不套** {success,data}，错误体是裸 {error:"…"}）──
    /** 400：请求体不是合法 JSON，后面接解析器文案（V8 / Jackson 不同，不构成契约）。 */
    public static final String ERROR_BODY_PARSE = "请求体解析失败：";
    /** 400：{@code String(element.id || '')} 为空。 */
    public static final String ERROR_ID_REQUIRED = "element.id 必填";
    /** 502：模型调用抛错，后面接 {@code error.message || '未知错误'}。 */
    public static final String ERROR_LLM_FAILED = "AI 审核服务调用失败：";
    /** {@code error.message} 为假值时的回落。 */
    public static final String ERROR_UNKNOWN = "未知错误";
    /** 502：模型回复剥掉 ``` 围栏后仍解析不出 JSON。 */
    public static final String ERROR_REVIEWS_PARSE = "AI 审核结果解析失败";

    // ── item 形状 ──
    /** item.id 前缀，随后是 sha1 十六进制的**前 12 位**。 */
    public static final String ID_PREFIX = "nr-";
    /** Node: {@code sha12(...)} 的 {@code .slice(0, 12)}。 */
    public static final int ID_HASH_LENGTH = 12;
    /** item.kind 恒为此值。 */
    public static final String ITEM_KIND = "node-review";
    /** item.status 恒为此值。 */
    public static final String ITEM_STATUS = "suggested";
    /** severity 白名单；不在表内（含空串）一律回落 SEVERITY_DEFAULT。 */
    public static final String[] SEVERITY_WHITELIST = {
            "error",
            "warning",
            "info",
    };
    /** severity 的回落值。 */
    public static final String SEVERITY_DEFAULT = "warning";
    /** {@code rv.issueType || rv.type || 'style'} 的最终回落。 */
    public static final String ISSUE_TYPE_DEFAULT = "style";
}

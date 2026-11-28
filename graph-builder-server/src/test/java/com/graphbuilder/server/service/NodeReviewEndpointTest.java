package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.service.NodeReviewRoutes.Harness;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /api/graph-builder/tools/node-review} 的响应契约，逐场景对齐
 * {@code parity/dump-nodereview.js} 在 Node 版真实路由上的实跑输出
 * （B 段 {@code templateSpec} 27 例 + C 段 {@code routes} 75 例，
 * 状态码 200×57 / 400×10 / 404×2 / 502×6）。
 *
 * <p><b>响应外壳是专有的</b>：成功体 {@code ["items","generatedAt"]}、失败体 {@code ["error"]}，
 * <b>不套</b> {@code {success,data}}、也<b>没有</b> {@code error.code}——这是全工程第三个
 * 这样的端点（前两个是 {@code /healthz} 与 {@code POST /api/org-graph/generate}）。
 * 前端 {@code GraphDisplayView} 直接 {@code fetch} 它并读 {@code json.items}，
 * 套壳会让它拿到 undefined。
 *
 * <p>模型自由文本走<b>录制回放</b>：golden 的每条 {@code llmCalls[]} 都记了
 * {@code {system, opts, prompt, reply, throws}}，{@code NodeReviewRoutes.StubLlm} 按次序消费
 * {@code reply}/{@code throws}，并把实际发出的 {@code (prompt, system, options)} 逐字回比。
 * 于是 prompt 里那 43 个 {@code ═} 分隔线、35 行审核要求、模板字段定义小节全都是
 * <b>Node 录制、Java 回放</b>，两侧的文案常量又都由 {@code parity/emit-nodereview-text.py}
 * 从 Node 源机械抽取——文案抄错的路被堵死两次。
 *
 * <p>五类最容易被「顺手统一掉」的行为各有专门场景钉住：
 * <ul>
 *   <li><b>四道丢弃门禁的次序</b>：{@code itemSuggestionOnlyIsSkipped}（只有 suggestion ⇒
 *       过了第 2 道、死在第 4 道）、{@code itemNewValueEqualsCurrentIsBlanked}（newValue 被清空但
 *       条目保留）、{@code itemNewValueEqualsCurrentAndNoIssueIsSkipped}（清空后 issue 也空 ⇒ 丢）
 *       三条互为对照，任意一道挪位都会红；</li>
 *   <li><b>两处刻意不调模型</b>：{@code onlyRawFieldNoModelCall} / {@code emptyDataNoModelCall} /
 *       {@code emptyFieldKeysArrayNoModelCall} 都是 {@code llm=0} 且 200 + 空 items；</li>
 *   <li><b>{@code kind === 'edge'} 是严格比较</b>：{@code kindUppercaseEdgeIsNotEdge} 的
 *       contextLine 首段渲染成「当前审核元素：EDGE #e1」、连线段照样出现，
 *       但 prompt 正文走的是<b>节点</b>分支；</li>
 *   <li><b>{@code kind === 'edge'} 的严格比较在模板通道上同样致命</b>：
 *       {@code kindUppercaseEdgeReadsNodeTypes}（{@code kind:'EDGE'} + 同时给出
 *       {@code nodeType} 与 {@code edgeType}）在 Node 那边读的是 <b>node_types</b>，
 *       Java 一旦放宽成 {@code equalsIgnoreCase} 就会整段换成边字段定义；</li>
 *   <li><b>{@code t.type === elementType} 也是严格比较</b>：模板里把 {@code type} 写成数字时
 *       永不匹配（{@code numericTemplateTypeNeverMatches} / {@code numericTemplateTypeOmitsSpecBlock}），
 *       而 {@code types.length === 1} 的兜底<b>与类型无关</b>、照样命中
 *       （{@code numericEdgeTypeSingleFallback}）——Java 侧一旦把比较宽松化成
 *       {@code jsString(t.type).equals(elementType)}，prompt 里就会凭空多出一个模板小节；</li>
 *   <li><b>502 的三种文案</b>：{@code llmThrowsIs502}（带 message）、
 *       {@code llmThrowsWithEmptyMessageFallsBack}（{@code error.message} 为空 ⇒ 未知错误）、
 *       {@code replyUnparsableIs502} / {@code replyEmptyStringIs502} / {@code replyNullIs502}
 *       （解析失败，文案<b>不带</b>原因）；</li>
 *   <li><b>{@code item.id} 的 sha1 种子</b>：{@code 'nr-' + sha1(elementId + field + issueType +
 *       (newValue || issue)).slice(0,12)}，四段<b>直接拼接无分隔符</b>——
 *       {@code itemIdIsSha12OfSeed} 与 {@code itemIdUsesNewValueWhenPresent} 把哈希值本身钉死，
 *       拼接顺序或截断长度错一位就红。</li>
 * </ul>
 *
 * <p>端点不落盘，场景之间没有先后状态，所以用<b>每方法一份</b>的 {@code @TempDir} 重新装配
 * （与 {@code GenerateEndpointTest} 同形状），只有覆盖守卫与 LLM 全局计数是类级静态的。
 */
@DisplayName("AI 建图路由：POST /tools/node-review 的 102 个场景（四道门禁 + 录制回放 + 专有外壳）")
class NodeReviewEndpointTest {

    @TempDir
    Path dataDir;

    private Harness harness;

    @BeforeEach
    void setUp() throws IOException {
        harness = NodeReviewRoutes.harness(dataDir);
    }

    @AfterAll
    static void guardSections() {
        NodeReviewRoutes.assertSectionSize();
        NodeReviewRoutes.assertCovered();
        NodeReviewRoutes.assertLlmTotals();
    }

    private void run(String name) {
        NodeReviewRoutes.assertScenario(harness, name);
    }

    // ── B 段：buildTemplateFieldSpec ──

    @Test
    @DisplayName("B 段 27 例：模板字段定义既走完整 Node 镜像（含读盘），也走纯 core（模板取自 golden）")
    void templateSpecMatchesNode() {
        for (String name : NodeReviewRoutes.templateSpecNames()) {
            JsonNode record = NodeReviewRoutes.templateSpecRecord(name);
            String expected = record.path("result").asText();
            assertThat(NodeReviewRoutes.templateSpecOf(harness, name))
                    .as("templateSpec.%s（完整镜像：resolve + 读盘 + 解析 + 匹配）", name)
                    .isEqualTo(expected);
            assertThat(NodeReviewRoutes.templateSpecFromGoldenTemplate(name))
                    .as("templateSpec.%s（纯 core：模板直接取自 golden）", name)
                    .isEqualTo(expected);
            NodeReviewRoutes.markCovered("templateSpec", name);
        }
    }

    // ── C 段：路由面 ──

    @Test
    @DisplayName("请求体与 element.id 门禁：解析失败 400，id 走 JS 真值口径")
    void requestBodyAndIdGate() {
        run("malformedBody");
        run("emptyRawBody");
        run("whitespaceOnlyRawBody");
        run("noBodyAtAll");
        run("emptyJsonObject");
        run("missingElement");
        run("elementWithoutId");
        run("elementIdEmptyString");
        run("elementIsString");
        run("elementIdNumeric");
        run("elementIdWhitespaceOnly");
        run("elementIdZeroIsFalsy");
        run("dataIsStringAtRoute");
    }

    @Test
    @DisplayName("fieldLines 为空 ⇒ 200 + 空 items 且一次都不调模型")
    void emptyFieldLinesSkipsModel() {
        run("onlyRawFieldNoModelCall");
        run("emptyDataNoModelCall");
        run("emptyFieldKeysArrayNoModelCall");
    }

    @Test
    @DisplayName("资产解析：assetId 非法按 e.statusCode||404 出门，模板缺失/损坏不阻断审核")
    void assetResolutionAndTemplateSpec() {
        run("unknownAssetIs404");
        run("assetIdTrimmed");
        run("assetWithoutTemplateFile");
        run("assetWithCorruptTemplate");
        run("assetIdNonString");
        run("noAssetIdSkipsTemplateSpec");
        run("numericTemplateTypeOmitsSpecBlock");
    }

    @Test
    @DisplayName("prompt 组装：模板小节差 3 行、contextLine 五段真值门禁、opts 恒 maxTokens 12000")
    void promptAssembly() {
        run("nodePromptWithContext");
        run("edgePromptWithEndpoints");
        run("edgeSourceWithoutTargetOmitsLine");
        run("promptWithoutTemplateSpecBlock");
        run("promptWithDomainAndGroupKey");
        run("fieldKeysRestrictPromptLines");
        run("llmOptsAreMaxTokens12000");
    }

    @Test
    @DisplayName("回包剥壳与三条 502：围栏两个 replace 依次执行、解析失败文案不带原因")
    void replyParsingAndFences() {
        run("replyMarkdownFenceStripped");
        run("replyIsBareArray");
        run("replyWithoutReviewsKey");
        run("replyReviewsNotArray");
        run("replyUnparsableIs502");
        run("replyEmptyStringIs502");
        run("replyNullIs502");
        run("llmThrowsIs502");
        run("llmThrowsWithEmptyMessageFallsBack");
        run("llmThrowsWithLongMessage");
    }

    @Test
    @DisplayName("item 归一：四道丢弃门禁的次序、别名链、severity 白名单、id 的 sha1 种子")
    void itemNormalizationGates() {
        run("itemFieldMissingIsSkipped");
        run("itemFieldBlankIsSkipped");
        run("itemNoIssueNoSuggestionIsSkipped");
        run("itemIssueOnlyKept");
        run("itemSuggestionOnlyIsSkipped");
        run("itemNewValueEqualsCurrentIsBlanked");
        run("itemNewValueEqualsJoinedArray");
        run("itemNewValueEqualsCurrentAndNoIssueIsSkipped");
        run("itemAliasKeysProblemSuggestNewValue");
        run("itemAliasKeyValue");
        run("itemSeverityWhitelist");
        run("itemIssueTypeAliasAndDefault");
        run("itemIdIsSha12OfSeed");
        run("itemIdUsesNewValueWhenPresent");
        run("itemPayloadKeyOrder");
        run("itemsPreserveReplyOrder");
        run("reviewEntryNotObjectIsSkipped");
        run("replyBareArrayOfNonObjects");
        run("reviewEntryNullFieldCoerced");
        run("currentValueObjectStringifiedForCompare");
    }

    @Test
    @DisplayName("kind 归一与 contextLine 分支：=== 'edge' 是严格比较，大写 EDGE 走节点分支")
    void kindAndContextLine() {
        run("kindDefaultsToNode");
        run("kindUppercaseEdgeIsNotEdge");
        run("kindEdgeWithoutEndpoints");
        run("contextLineMinimal");
        run("contextNameFalsyOmitted");
        run("groupKeyWhitespaceOnlyOmitted");
        run("groupKeyNonString");
        run("sourceWithoutTargetOmitsLine");
        run("fieldKeysNotArrayIsIgnored");
        run("fieldKeysNullIsIgnored");
        run("dataMissingEntirely");
    }

    @Test
    @DisplayName("当前值比较与固定时钟：newValue 与当前值同则清空，generatedAt 逐字可比")
    void currentValueComparisonAndClock() {
        run("newValueMatchesNumericCurrentValue");
        run("newValueDiffersOnlyByWhitespace");
        run("missingFieldCurrentValueIsEmpty");
        run("generatedAtMatchesFixedClock");
    }

    // ── 控制器独有、golden 表达不出来的两条 ──

    /**
     * 请求体<b>恒按 UTF-8 读字节</b>，不看 {@code Content-Type} 里的 charset。
     *
     * <p>Node 侧是 {@code Buffer.concat(chunks).toString('utf8')}；Spring 的
     * {@code @RequestBody String} 会走 {@code StringHttpMessageConverter}，按请求头 charset 解码
     * （缺省才回落 {@code server.servlet.encoding.charset}）——客户端写 {@code charset=gbk}
     * 时两侧就会解出不同的字符串，而 prompt 里的中文字段值会整段乱码。
     * {@code GraphBuilderToolsController} 直接读 {@code getInputStream()} 把这条分叉面消掉，
     * 这里把它钉住。
     */
    @Test
    @DisplayName("声明 charset=gbk 也按 UTF-8 解码请求体（对齐 Node 的 Buffer.toString('utf8')）")
    void requestBodyIsAlwaysDecodedAsUtf8() throws IOException {
        String body = "{\"element\":{\"id\":\"n1\",\"kind\":\"node\",\"data\":{\"name\":\"余额查询\"}},"
                + "\"fieldKeys\":[\"name\"]}";
        harness.llm().script(NodeReviewRoutes.replayScenario("{\"reviews\":[]}"));

        MockHttpServletRequest request = new MockHttpServletRequest("POST",
                "/api/graph-builder/tools/node-review");
        request.setContentType("application/json; charset=gbk");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));

        ResponseEntity<ObjectNode> response = harness.controller().nodeReview(request);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(harness.llm().calls).hasSize(1);
        assertThat(harness.llm().calls.get(0).prompt()).contains("- name：余额查询");
    }

    /**
     * golden 的 {@code bodyKeys} 已经钉住了成功体是 {@code ["items","generatedAt"]}，
     * 这条补的是<b>失败体的形状</b>：裸 {@code {error:"一句话"}}、没有 {@code error.code}、
     * 也没有 {@code success} 键——它一旦被 {@code GlobalExceptionHandler} 接走就会变成
     * {@code {success:false,error:{code,message}}}，前端读 {@code json.items} 拿到 undefined
     * 而且<b>看不到</b>原因（它会去读 {@code json.error}，那是个对象不是字符串）。
     */
    @Test
    @DisplayName("失败体是裸 {error:\"…\"}，绝不落到 GlobalExceptionHandler 的标准外壳")
    void errorBodyStaysBare() throws IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("POST",
                "/api/graph-builder/tools/node-review");
        request.setContentType("application/json");
        request.setContent("{}".getBytes(StandardCharsets.UTF_8));

        ResponseEntity<ObjectNode> response = harness.controller().nodeReview(request);
        ObjectNode body = response.getBody();

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(body).isNotNull();
        assertThat(Json.stringify(body)).isEqualTo("{\"error\":\"element.id 必填\"}");
        assertThat(body.get("error").isTextual()).as("error 必须是字符串，不是对象").isTrue();
        assertThat(body.has("success")).isFalse();
        assertThat(response.getHeaders().getFirst("Content-Type"))
                .isEqualTo("application/json; charset=utf-8");
    }
}

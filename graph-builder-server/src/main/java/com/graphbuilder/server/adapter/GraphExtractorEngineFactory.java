package com.graphbuilder.server.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.extract.GraphExtractor;
import com.graphbuilder.core.extract.RoutedExtractorLlm;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.server.spi.ExtractEngineFactory;

import java.util.Map;

/**
 * {@link ExtractEngineFactory} 的默认实现：{@code new GraphExtractor(options, routedLlm)}。
 *
 * <p>出网那一层是 {@link RoutedExtractorLlm}：按 {@code options.llmRoute} 走公网
 * OpenAI 兼容协议（{@code https.request}，端口恒 443，超时 300s），只用
 * {@link HttpTransport} ⇒ <b>零新增依赖</b>，宿主想接管网络出口只需覆盖
 * {@code HttpTransport} 这一个 Bean。
 *
 * <p>⚠ 内网 ccbNewClient 信封分支已随离线模块整体删除。私有化部署要在<b>本类</b>这一层
 * 接管抽取链路（否则 {@code /extract} 与 {@code /fill-gaps} 会分属两条通道），做法是注册一个
 * {@link GraphExtractor.LlmCall} Bean：装配层（{@code GraphBuilderServerConfiguration
 * .extractEngineFactory}）解析到它就用它、否则原样退回 {@link RoutedExtractorLlm}，
 * 保证现网调用序列不变。要连分块 / 续跑一起换掉时，改注册 {@code ExtractEngineFactory} Bean。
 *
 * <p>{@code env} 只被读一个键：{@code LLM_REASONING_EFFORT}（{@code route.provider === 'custom'}
 * 时决定 {@code reasoning_effort}，{@code off} 恢复默认思考）。装配时由
 * {@code GraphBuilderServerConfiguration.modelEnv(properties)} 提供，于是宿主既可以用环境变量、
 * 也可以用 {@code graphbuilder.llm.reasoning-effort} 属性配。
 *
 * <p>⚠ 注入的 {@code llmCall} 要自己复刻 {@code _callLLM} 那六处分叉里与通道无关的四条：
 * system 为假值时整条 system 消息不下发、不判 HTTP 状态码、超时文案
 * {@code LLM 请求超时（300s）}、返回 {@code null} 不折成空串（见 {@link RoutedExtractorLlm}
 * 的类注释）。
 *
 */
public final class GraphExtractorEngineFactory implements ExtractEngineFactory {

    private final Map<String, String> env;
    private final HttpTransport transport;
    private final GraphExtractor.LlmCall llmCall;

    public GraphExtractorEngineFactory(Map<String, String> env, HttpTransport transport) {
        this(env, transport, null);
    }

    /**
     * @param llmCall 离线 / 宿主的出网通道；{@code null} 表示用内置的 {@link RoutedExtractorLlm}
     *                （公网 OpenAI 兼容单通道，按 {@code options.llmRoute} 出网）
     */
    public GraphExtractorEngineFactory(Map<String, String> env, HttpTransport transport,
                                       GraphExtractor.LlmCall llmCall) {
        if (transport == null) {
            throw new IllegalStateException("GraphExtractorEngineFactory 需要 HttpTransport 实例");
        }
        this.env = env == null ? Map.of() : env;
        this.transport = transport;
        this.llmCall = llmCall;
    }

    @Override
    public ExtractEngine create(JsonNode options) {
        GraphExtractor.LlmCall llm = llmCall != null ? llmCall
                : new RoutedExtractorLlm(options == null ? null : options.get("llmRoute"), env, transport);
        GraphExtractor extractor = new GraphExtractor(options, llm);
        return extractor::extractFromDocsResumable;
    }
}

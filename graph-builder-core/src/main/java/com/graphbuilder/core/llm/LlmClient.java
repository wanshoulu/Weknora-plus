package com.graphbuilder.core.llm;

/**
 * 单轮 JSON 生成客户端 SPI。
 *
 * <p>移植自 {@code callLLMJson(prompt, system, opts)}。默认系统提示词与温度必须与 Node 侧一致
 * （temperature=0.2：结构化 JSON 输出要低温；maxTokens 默认 8192；超时默认 300s），
 * 否则同一段 prompt 的产物会漂移。
 *
 * <p>实现方：
 * <ul>
 *   <li>{@link RoutedLlmClient} —— env 驱动，逐字对齐 {@code tools/llm-client.js} 的
 *       {@code callLLMJson}：公网内置路由表（deepseek-chat 优先 → qwen-plus 回退）与
 *       自定义 OpenAI 兼容网关（{@code LLM_*} 三件套）同一个入口；</li>
 *   <li>{@code server} 侧的 {@code OpenAiCompatibleLlmClient} —— properties 驱动的近似实现，
 *       供宿主用 {@code graph-builder.llm.*} 直接钉死路由。</li>
 * </ul>
 *
 * <p><b>离线 / 私有模型的接法</b>：内网 ccbNewClient 信封实现已随离线模块整体删除。
 * 直接实现本接口并注册成 Bean 即可整体接管（装配层 {@code @ConditionalOnMissingBean} 让位，
 * 建议 {@code @Order(100)}），不要修改上面两个实现。两条硬约束：
 * <ul>
 *   <li>{@link #route()} 必须返回<b>非 null 且 {@code apiKey} 非空</b>的伪路由——五处
 *       「有没有模型」的门禁都读它，给 null 会让 {@code /audit} 静默 fail-open、
 *       {@code /fill-gaps} 恒 503；</li>
 *   <li>本接口<b>覆盖不到</b> {@code POST /extract}：那一面是另一个调用点
 *       {@code GraphExtractor.LlmCall}，两者必须同源（见 docs/04-integration-guide.md §4）。</li>
 * </ul>
 */
public interface LlmClient {

    String DEFAULT_SYSTEM_PROMPT = "你是图谱建模专家，输出严格 JSON，不输出任何解释。";
    int DEFAULT_MAX_TOKENS = 8192;
    double DEFAULT_TEMPERATURE = 0.2d;
    long DEFAULT_TIMEOUT_MILLIS = 300_000L;

    /** 调用选项。{@code maxTokens<=0} 或 {@code timeoutMillis<=0} 时取默认值。 */
    record Options(int maxTokens, double temperature, long timeoutMillis) {

        public static Options defaults() {
            return new Options(DEFAULT_MAX_TOKENS, DEFAULT_TEMPERATURE, DEFAULT_TIMEOUT_MILLIS);
        }

        public int maxTokensOr(int fallback) {
            return maxTokens > 0 ? maxTokens : fallback;
        }

        public double temperatureOr(double fallback) {
            return temperature > 0 ? temperature : fallback;
        }

        public long timeoutOr(long fallback) {
            return timeoutMillis > 0 ? timeoutMillis : fallback;
        }
    }

    /** 是否已配置可用模型（对应 route.apiKey 非空判定）。 */
    boolean available();

    /** 当前生效的路由，未配置时返回 null。 */
    LlmRoute route();

    /** 单轮生成，返回模型输出的文本内容（调用方负责解析其中的 JSON）。 */
    String chat(String prompt, String system, Options options);

    default String chat(String prompt) {
        return chat(prompt, DEFAULT_SYSTEM_PROMPT, Options.defaults());
    }
}

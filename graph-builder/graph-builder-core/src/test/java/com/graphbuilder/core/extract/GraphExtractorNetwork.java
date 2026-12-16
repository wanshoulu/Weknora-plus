package com.graphbuilder.core.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.HttpTransportException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 出网七段（K–Q）共用的两个假件：脚本化 {@code _callLLM}、脚本化 {@code https.request}。
 * 两者都是生成器里 {@code scriptLlm} / {@code installFakeHttps} 的逐字对位物——
 * <b>连记录形状的键序都一样</b>，于是 golden 里的 {@code calls} / {@code https} 可以直接逐字比。
 *
 * <p>生成器原本还有第三个假件 {@code installFakeOffline}（内网信封通道），它对应的 Java 模块
 * 已整体删除，golden K 段的那一面对比也随之去掉（见 docs/03-parity-testing.md §3.22）。
 *
 * <h2>为什么假 {@code _callLLM} 用「脚本用尽即抛」而不是「返回空串」</h2>
 * 空串会让「多调用了一次」在两侧都<b>静默通过</b>（Node 侧多出来的那次拿到空串、走 parseError 分支，
 * Java 侧压根没那次调用，产物却可能一样）。抛错则让多调用变成一条
 * {@code …失败（非致命，跳过）: script exhausted at call N} 的日志差异，必红。
 * 生成器与这里用的是同一句话，所以 golden 里出现它就等于夹具写漏了脚本项
 * （3D-2b 夹具体检用这条规则抓出 6 处 OVER / 5 处 UNDER）。
 */
final class GraphExtractorNetwork {

    /** 生成器 {@code docIdOf} 的那条正则：从抽取 prompt 里反查 doc id。 */
    private static final Pattern DOC_MARKER = Pattern.compile("--- Document \\d+ \\(([^)]*)\\):");

    /** {@code systemPrompt === undefined} 在 golden 里的记法。 */
    static final String UNDEFINED = "__undefined__";

    private GraphExtractorNetwork() {
    }

    static boolean truthy(JsonNode value) {
        return JsonValues.truthy(value);
    }

    /** {@code args.recordPrompts !== false}。 */
    static boolean recordPrompts(JsonNode args) {
        JsonNode flag = args == null ? null : args.get("recordPrompts");
        return !(flag != null && flag.isBoolean() && !flag.booleanValue());
    }

    /** 从抽取 prompt 里抠 doc id（{@code concurrency > 1} 时 prompt 上下文不是契约，只记这个）。 */
    static String docIdOf(String prompt) {
        Matcher matcher = DOC_MARKER.matcher(prompt == null ? "" : prompt);
        return matcher.find() ? matcher.group(1) : "<no-doc-marker>";
    }

    /** {@code args.env}：值为 JSON {@code null} 表示「删掉这个环境变量」。 */
    static Map<String, String> env(JsonNode env) {
        Map<String, String> values = new LinkedHashMap<>();
        if (env != null && env.isObject()) {
            env.fields().forEachRemaining(entry -> {
                if (!entry.getValue().isNull()) {
                    values.put(entry.getKey(), entry.getValue().asText());
                }
            });
        }
        return values;
    }

    /**
     * 脚本化假 {@code _callLLM}：按调用序消费 {@code args.script}。
     *
     * <p>脚本项三种形状：字符串（正文）、{@code {text}}（正文）、{@code {error}}（抛）、
     * {@code {undefined: true}}（返回 {@code null} = JS 的 {@code undefined}，
     * 对应 {@code choices[0].message.content} 缺失那条真实可达的支路）。
     */
    static final class ScriptedLlm implements GraphExtractor.LlmCall {

        private final JsonNode script;
        private final ArrayNode calls;
        private final boolean recordPrompts;
        private int next;

        ScriptedLlm(JsonNode script, ArrayNode calls, boolean recordPrompts) {
            this.script = script == null ? Json.arr() : script;
            this.calls = calls;
            this.recordPrompts = recordPrompts;
        }

        @Override
        public String call(String prompt, String systemPrompt) {
            JsonNode step = next < script.size() ? script.get(next) : null;
            next += 1;
            ObjectNode entry = Json.obj();
            if (recordPrompts) {
                if (prompt == null) {
                    entry.putNull("prompt");
                } else {
                    entry.put("prompt", prompt);
                }
            } else {
                entry.put("doc", docIdOf(prompt));
            }
            entry.put("system", systemPrompt == null ? UNDEFINED : systemPrompt);
            calls.add(entry);
            if (step == null) {
                throw new GraphExtractor.LlmCallException("Error", "script exhausted at call " + next);
            }
            if (step.isObject()) {
                if (truthy(step.get("error"))) {
                    throw new GraphExtractor.LlmCallException("Error", step.get("error").asText());
                }
                if (truthy(step.get("undefined"))) {
                    return null;
                }
                JsonNode text = step.get("text");
                return text == null || text.isNull() ? "" : text.asText();
            }
            return step.isTextual() ? step.asText() : "";
        }

        int callCount() {
            return next;
        }
    }

    /** 按 {@code args.script} 造一个假 {@code LlmCall} 并把调用记录收进 {@code calls}。 */
    static ScriptedLlm scripted(JsonNode args, ArrayNode calls) {
        return new ScriptedLlm(args == null ? null : args.get("script"), calls, recordPrompts(args));
    }

    /**
     * 假 {@code https.request}：记录 {@code (hostname, port, path, method, headers, timeoutMs, body)}
     * 七元组（<b>键序与生成器一致</b>，header 值一律字符串化），按脚本回放
     * {@code {body[, status]}} / {@code {error}} / {@code {timeout}}。
     */
    static final class ScriptedTransport implements HttpTransport {

        private final JsonNode script;
        private final ArrayNode calls;
        private int next;

        ScriptedTransport(JsonNode script, ArrayNode calls) {
            this.script = script == null ? Json.arr() : script;
            this.calls = calls;
        }

        @Override
        public Result exchange(Request request) {
            ObjectNode call = Json.obj();
            Matcher url = RoutedExtractorLlm.REQUEST_URL.matcher(request.url());
            if (url.matches()) {
                call.put("hostname", url.group(1));
                call.put("port", Integer.parseInt(url.group(2)));
                call.put("path", url.group(3));
            } else {
                call.put("hostname", request.url());
                call.put("port", RoutedExtractorLlm.PUBLIC_PORT);
                call.put("path", "");
            }
            call.put("method", request.method());
            ObjectNode headers = Json.obj();
            request.headers().forEach(headers::put);
            call.set("headers", headers);
            call.put("timeoutMs", request.timeoutMillis());
            if (request.body() == null) {
                call.putNull("body");
            } else {
                call.put("body", request.body());
            }
            calls.add(call);

            JsonNode step = next < script.size() ? script.get(next++) : Json.obj();
            if (truthy(step.get("timeout"))) {
                // Node: req.setTimeout 的回调里 req.destroy(new Error('LLM 请求超时（300s）'))
                throw new HttpTransportException(RoutedExtractorLlm.TIMEOUT_MESSAGE, true);
            }
            if (truthy(step.get("error"))) {
                throw new HttpTransportException(step.get("error").asText(), false);
            }
            int status = step.has("status") && !step.get("status").isNull() ? step.get("status").asInt() : 200;
            JsonNode body = step.get("body");
            return new Result(status, body == null || body.isNull() ? "" : body.asText());
        }
    }
}

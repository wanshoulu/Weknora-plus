package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code /healthz} 的响应壳：恒三键 {@code {ok, service, time}}，键序即契约。
 *
 * <p>对应 {@code server.js:80-84}：
 * <pre>
 *   const health = { ok: true, service: 'graph-builder', time: new Date().toISOString() };
 *   if (offlineModel.isOfflineMode()) health.models = offlineModel.describe();
 * </pre>
 *
 * <p>⚠ 第二行随离线信封模块整体删除：{@code models} 这个键不再有生产者，探针恒三键。
 * 离线 / 私有化部署「内网模型通道到底通不通」的自证改由两个既有接缝负责
 * （{@code LlmClient.available()} 与 {@code EmbeddingService.embeddingStatus()}）。
 * 不要顺手往这里加键——{@code /healthz} 是探针端点，
 * 多一个键就多一个失败面，也会把「不套 {@code {success,data}} 包装」这条契约搅浑。
 */
@DisplayName("/healthz 的响应壳：恒三键")
class HealthControllerTest {

    private static List<String> keys(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    @Test
    @DisplayName("恰好三键：没有 models，也不套 {success,data} 包装")
    void hasExactlyThreeKeys() {
        JsonNode health = new HealthController().health();

        assertThat(keys(health)).containsExactly("ok", "service", "time");
        assertThat(health.path("ok").asBoolean()).isTrue();
        assertThat(health.path("service").asText()).isEqualTo("graph-builder");
        assertThat(health.has("models")).isFalse();
        assertThat(health.has("success")).isFalse();
        assertThat(health.has("data")).isFalse();
    }

    @Test
    @DisplayName("time 是 ISO-8601 的 UTC 串（Node 用 new Date().toISOString()）")
    void timeIsIso8601Utc() {
        JsonNode health = new HealthController().health();

        assertThat(health.path("time").asText())
                .matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");
        assertThat(Json.write(health)).startsWith("{\"ok\":true,\"service\":\"graph-builder\",\"time\":\"");
    }
}

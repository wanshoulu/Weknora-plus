package com.graphbuilder.server.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.Timestamps;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;


/**
 * 健康检查，对应 Node 侧 {@code server.js} 的 {@code /healthz} 与 {@code /api/health}。
 *
 * <p>响应体不使用 {@code {success,data}} 包装（探针直接读 {@code ok} 字段），恒三键：
 * {@code {ok, service, time}}，键序即契约。
 *
 * <p>历史：Node 在 {@code MODEL_MODE=offline} 时会在末尾多一个 {@code models} 键
 * （{@code offlineModel.describe()}）。离线信封模块整体删除后这个键不再有生产者；
 * 离线 / 私有化部署的通道自证<b>不</b>在这个端点上：{@code LlmClient.route()} 与
 * {@code EmbeddingService.embeddingStatus()} 是内部判据（都不对外暴露），验收办法见
 * docs/04-integration-guide.md §8 的 ⑩e。本端点保持恒三键。
 */
@RestController
public class HealthController {

    @GetMapping({"/healthz", "/api/health"})
    public ObjectNode health() {
        ObjectNode health = Json.obj();
        health.put("ok", true);
        health.put("service", "graph-builder");
        health.put("time", Timestamps.now());
        return health;
    }
}

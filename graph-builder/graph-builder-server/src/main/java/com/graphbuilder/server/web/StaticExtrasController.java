package com.graphbuilder.server.web;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 固定静态路由：对齐 Node 版 {@code server.js} 里写在路由分发最前面的几条硬编码分支。
 *
 * <p>{@code /docs/*}、{@code /tools/*} 由 {@code WebStaticConfiguration} 的资源 handler 托管，
 * 这里只保留必须用控制器才能表达的一条：{@code /favicon.ico} 固定 204 空响应。
 * 控制器优先级高于 {@code /**} 资源 handler，所以即使 dist 里有 favicon 也与 Node 行为一致。
 */
@RestController
public class StaticExtrasController {

    @GetMapping("/favicon.ico")
    public ResponseEntity<Void> favicon() {
        return ResponseEntity.noContent().build();
    }
}

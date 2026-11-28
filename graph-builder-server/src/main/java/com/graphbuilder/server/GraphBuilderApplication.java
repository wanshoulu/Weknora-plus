package com.graphbuilder.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * graph-builder 服务入口（对应 Node 侧 {@code server.js}）。
 *
 * <p>可独立运行，也可作为库被宿主平台引入：宿主只需
 * {@code @Import(GraphBuilderServerConfiguration.class)} 并配置 {@code graph-builder.*}，
 * 详见 docs/04-integration-guide.md。
 */
@SpringBootApplication
public class GraphBuilderApplication {

    public static void main(String[] args) {
        SpringApplication.run(GraphBuilderApplication.class, args);
    }
}

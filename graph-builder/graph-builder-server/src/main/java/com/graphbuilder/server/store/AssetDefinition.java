package com.graphbuilder.server.store;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;

/**
 * 资产定义（注册表记录 + 派生路径），对应 Node 侧 {@code buildRegistryAsset(record)} 的返回值。
 *
 * <p>资产与模板概念隔离：自建资产的私有模板放在资产目录（{@code template.json}），不进模板库。
 */
public record AssetDefinition(
        String assetId,
        String name,
        String description,
        String createdAt,
        Path storageDir,
        Path manifestPath,
        Path draftPath,
        Path templatePath,
        ObjectNode registry) {
}

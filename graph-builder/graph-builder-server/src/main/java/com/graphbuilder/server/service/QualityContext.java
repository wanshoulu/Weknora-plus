package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 质检上下文：本次扫描使用的源模型及其来源。
 *
 * @param model       规范化后的 SourceModel（可为 null）
 * @param modelSource 来源：request / draft / staged / version / derived / none
 * @param modelDerived 源模型是否为「按文档反推」（此时源表层不计分）
 */
public record QualityContext(ObjectNode model, String modelSource, boolean modelDerived) {

    public static QualityContext none() {
        return new QualityContext(null, "none", false);
    }
}
